package a8.encode

import java.util.concurrent.{ConcurrentHashMap, CountDownLatch}
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}

/** Where a program's schemas are kept by schema hash beyond the program: a schema registry (spec/README.md,
  * section 11). An app gives one to the MarshalContext; what is behind it (a table, an endpoint, a file) is the
  * app's. Both operations block, as a call does on a virtual thread, and answer Left with the failure. The library
  * checks every descriptor a Resolver answers against the hash it was asked for, so a Resolver needs no trust.
  */
trait Resolver {

  /** The descriptor, in the JSON form, of each hash the registry holds, keyed by the hash in hex. A hash the
    * registry does not hold is left out: unknown is an answer. Left: the registry could not answer.
    */
  def resolve(hashes: Seq[String]): Either[String, Map[String, Array[Byte]]]

  /** Keeps descriptors in the JSON form. The registry computes each one's hash itself. */
  def register(descriptors: Seq[Array[Byte]]): Either[String, Unit]

  /** Tells the registry the program wrote or read messages under these hashes (in hex) since it last said so: the
    * registry keeps the last time each hash was used. A hash the registry does not hold is ignored.
    */
  def seen(hashes: Seq[String]): Either[String, Unit]
}

/** What reading a message does when nothing resolves the hash it was written under. */
enum UnknownSchema {

  /** Refuse the message with an UnknownSchemaException, which names the hash. The default. */
  case Refuse

  /** Answer the message's bytes and the hash undecoded, for a reader that stores or forwards what it reads. */
  case Pass
}

/** An app's choice of how its MarshalContext behaves.
  *
  * resolver: the app's schema registry; None: a schema is only what the program holds and what a caller sends.
  * waitForRegister: the first write of a message under a schema waits until the registry confirms the schema,
  * and fails when the registry cannot; otherwise the schema is registered in the background and the write goes
  * on. A registration that fails is tried again at the first write retryAfter or more later, so a registry that is
  * down, or an environment with none, is not asked again at every write. timeout: how long one call to the resolver
  * may take. unknown: what reading does with a writer's hash nothing resolves. seenEvery: how often the context
  * tells the resolver the hashes the program wrote or read since it last did (Resolver.seen); the first at once.
  * maxDepth: how many levels deep a message may nest (spec/README.md, sections 3 and 4), one that nests deeper being
  * refused; an IllegalArgumentException for one below 1 or past MarshalConfig.maxDepthLimit. A reader made with no
  * context (new Reader, Codec.decode) takes the setting of MarshalContext.shared. maxSchemaText: how many bytes long a
  * schema's canonical text may be (section 8): a descriptor whose text is longer is refused, and so is one whose
  * defaults are (section 11); an IllegalArgumentException for one below 1 or past MarshalConfig.maxSchemaTextLimit. A
  * schema compiled with no context (Schema.compile) takes the setting of MarshalContext.shared.
  */
final case class MarshalConfig(
    resolver: Option[Resolver] = None,
    waitForRegister: Boolean = false,
    retryAfter: java.time.Duration = java.time.Duration.ofMinutes(1),
    timeout: java.time.Duration = java.time.Duration.ofSeconds(5),
    unknown: UnknownSchema = UnknownSchema.Refuse,
    seenEvery: java.time.Duration = java.time.Duration.ofHours(1),
    maxDepth: Int = MarshalConfig.defaultMaxDepth,
    maxSchemaText: Int = MarshalConfig.defaultMaxSchemaText) {
  if (maxDepth < 1 || maxDepth > MarshalConfig.maxDepthLimit)
    throw new IllegalArgumentException(s"encode: the maxDepth $maxDepth is refused: a maxDepth is from 1 to ${MarshalConfig.maxDepthLimit}")
  if (maxSchemaText < 1 || maxSchemaText > MarshalConfig.maxSchemaTextLimit)
    throw new IllegalArgumentException(s"encode: the maxSchemaText $maxSchemaText is refused: a maxSchemaText is from 1 to ${MarshalConfig.maxSchemaTextLimit}")
}

object MarshalConfig {

  /** How many levels deep a message may nest when nothing is set: the same in every library, so a message within it is
    * read by each. 256 is under half of what overflowed a 512 KB stack in the libraries of the JVM, measured on Linux (576
    * levels), and some twenty times the deepest message measured (13). On Apple silicon 256 levels overflow 512 KB; a
    * thread's default there is 2 MB.
    */
  val defaultMaxDepth = 256

  /** The greatest maxDepth, which no setting passes, and is this library's own (spec/README.md, section 11): a reader calls
    * itself for each level of a type that holds itself. On Linux the least that overflowed a thread's default stack was 1,712
    * levels here and 1,080 in the Java library, which has the same maximum. On a stack of 512 KB it was 768 here: a program
    * that sets more than the default gives its threads the stack for it.
    */
  val maxDepthLimit = 1000

  /** How many bytes long a schema's canonical text may be when nothing is set. */
  val defaultMaxSchemaText: Int = 64 << 10

  /** The greatest maxSchemaText: a descriptor of a few kilobytes can describe a text of any length, and the text is made
    * whole to be hashed, so no setting passes this one number, the same in every library.
    */
  val maxSchemaTextLimit: Int = 1 << 20
}

/** A message read by MarshalContext.decodeFrom: the message, or with UnknownSchema.Pass the bytes undecoded. */
enum Decoded[+T] {
  case Message(value: T)

  /** A message whose writer's schema nothing resolved, as written: hash in hex, bytes in msgpack. */
  case Undecoded(hash: String, bytes: Array[Byte])
}

/** A message written under a schema hash nothing resolved: UnknownSchema.Refuse. resolverFailure: the resolver's
  * failure, when it failed rather than answered unknown.
  */
final class UnknownSchemaException(val messageName: String, val hash: String, val resolverFailure: Option[String])
    extends RuntimeException(
      s"$messageName: written under the schema $hash, which neither this program nor the schema registry holds" +
        resolverFailure.fold("")(f => s" ($f)"),
      null,
      false,
      false)

/** What a process knows of schemas: its own, those it resolved and those callers sent, each compiled once, and
  * which of its own it has registered. One per process, shared: MarshalContext.shared. Safe for use by many
  * threads.
  */
final class MarshalContext(initial: MarshalConfig = MarshalConfig()) {

  @volatile private var config: MarshalConfig = initial
  // the program's own and those the resolver answered, for the life of the process
  private val schemas = new ConcurrentHashMap[String, Schema]()
  // from descriptors callers sent, at most MarshalContext.maxSentSchemas and maxSentBytes
  private val sent = new ConcurrentHashMap[String, Schema]()
  private val sentBytes = new AtomicLong
  private val registered = new ConcurrentHashMap[String, MarshalContext.Registration]()
  private val transcoders = new ConcurrentHashMap[(String, String), Transcoder]()
  private val transcoderBytes = new AtomicLong
  // hashes written or read since the last report to the resolver; guarded by seenLock
  private val seenLock = new Object
  private var seenHashes = Set.empty[String]
  private var seenAt = Option.empty[Long] // System.nanoTime() when the last report started
  private var reporting = false

  /** Notes that the program wrote or read messages under these hashes (in hex). The context tells its resolver the
    * hashes it noted, in the background, at once the first time and then at most once per seenEvery; nothing waits
    * on it, and hashes a failed report did not tell are told with the next. writing and decodeFrom note what they
    * write and read; a program that reads by other means notes what it reads here.
    */
  def seen(hashes: String*): Unit = {
    val c = config
    val told = seenLock.synchronized {
      seenHashes ++= hashes
      val due = seenAt.forall(at => System.nanoTime() - at >= c.seenEvery.toNanos)
      if (c.resolver.isEmpty || reporting || seenHashes.isEmpty || !due) None
      else {
        val t = seenHashes
        seenHashes = Set.empty
        seenAt = Some(System.nanoTime())
        reporting = true
        Some(t)
      }
    }
    for (t <- told; resolver <- c.resolver)
      Thread.ofVirtual().start { () =>
        val failed = MarshalContext.within(c.timeout)(resolver.seen(t.toSeq)).isLeft
        seenLock.synchronized {
          reporting = false
          if (failed) seenHashes ++= t
        }
      }
  }

  /** Sets the context's configuration. What the context holds is kept: a schema does not change. */
  def configure(c: MarshalConfig): Unit = config = c

  def currentConfig: MarshalConfig = config

  /** How many levels deep a message this context reads may nest. */
  private[encode] def maxDepth: Int = config.maxDepth

  /** How many bytes long the canonical text of a schema this context compiles may be. */
  private[encode] def maxSchemaText: Int = config.maxSchemaText

  /** The schema of a codec the program holds, compiled from the codec's descriptor once. */
  def own[T](codec: Codec[T]): Schema = {
    val s = schemas.get(codec.schema)
    if (s != null) s
    else {
      val compiled =
        try codec.compileDescriptor(maxSchemaText)
        catch { case e: EncodeException if codec.descriptor.nonEmpty => throw e.at(codec.name) }
      schemas.put(codec.schema, compiled)
      compiled
    }
  }

  /** The schema of `hash` (64 hex digits), looked for in this order: what the context holds (the program's own
    * schemas and those resolved before), `sentDescriptor` (a descriptor a caller sent with the call, refused unless
    * it has that hash), then the resolver. None: none of them has it, or the resolver failed or passed its
    * timeout; a server then asks the caller for its descriptors.
    */
  def schema(hash: String, sentDescriptor: Array[Byte] = Array.emptyByteArray): Option[Schema] =
    find(hash, sentDescriptor)._1

  /** schema, and the resolver's failure when there was one. */
  private def find(hash: String, sentDescriptor: Array[Byte]): (Option[Schema], Option[String]) = {
    val held = Option(schemas.get(hash)).orElse(Option(sent.get(hash)))
    if (held.isDefined) (held, None)
    else if (sentDescriptor.nonEmpty) {
      val s = Schema.compileDescriptorJson(sentDescriptor, hash, maxSchemaText)
      MarshalContext.keep(sent, sentBytes, hash, s, s.size)
      (Some(s), None)
    } else {
      val c = config
      c.resolver match {
        case None => (None, None)
        case Some(resolver) =>
          MarshalContext.within(c.timeout)(resolver.resolve(Seq(hash))) match {
            case Left(failure) => (None, Some(s"the schema registry: $failure"))
            case Right(answered) =>
              answered.get(hash) match {
                case None => (None, None)
                case Some(text) =>
                  try {
                    val s = Schema.compileDescriptorJson(text, hash, maxSchemaText)
                    schemas.put(hash, s)
                    (Some(s), None)
                  } catch { case e: EncodeException => (None, Some(s"the schema registry's answer: ${e.getMessage}")) }
              }
          }
      }
    }
  }

  /** What a program does before the first write of a message under a codec's schema, and may do before every
    * write: the schema is registered once per process (MarshalConfig.waitForRegister says whether the write waits
    * for the registry, and so whether a registry's failure is thrown here). With no resolver, or a codec with no
    * descriptor, there is nothing to register.
    */
  def writing[T](codec: Codec[T]): Unit = {
    seen(codec.schema)
    val c = config
    c.resolver.filter(_ => codec.descriptor.nonEmpty).foreach { resolver =>
      val mine = new MarshalContext.Registration
      val existing = registered.get(codec.schema)
      // a registration that failed retryAfter or more ago is replaced by a new one
      val stale = existing != null && existing.failedAt.get.exists(at => System.nanoTime() - at >= c.retryAfter.toNanos)
      val won =
        if (existing == null) registered.putIfAbsent(codec.schema, mine) == null
        else stale && registered.replace(codec.schema, existing, mine)
      val r =
        if (won) {
          try own(codec)
          catch { case e: Throwable => finish(mine, Some(e.getMessage)); throw e }
          val run: Runnable = () => {
            // finished however the call ends: a registration left open would hold every later write that waits
            var failure = Option("the registration was interrupted")
            try failure = MarshalContext.within(c.timeout)(resolver.register(Seq(codec.descriptorBytes))).left.toOption
            finally finish(mine, failure)
          }
          if (c.waitForRegister) run.run() else Thread.ofVirtual().start(run)
          mine
        } else registered.get(codec.schema)
      if (c.waitForRegister) {
        r.done.await()
        r.failure.get.foreach(f => throw new EncodeException(s"${codec.name}: the schema ${codec.schema} is not registered: $f"))
      }
    }
  }

  /** Records a registration's outcome. A failed one is kept with the time it failed, so a write retryAfter or more
    * later tries again and the writes before that do not.
    */
  private def finish(r: MarshalContext.Registration, failure: Option[String]): Unit = {
    r.failure.set(failure)
    if (failure.isDefined) r.failedAt.set(Some(System.nanoTime()))
    r.done.countDown()
  }

  /** The transcoder from the writer's schema to the reader's, made once per pair. */
  def transcoder(writer: Schema, reader: Schema): Transcoder = {
    val key = (writer.hashHex, reader.hashHex)
    val held = transcoders.get(key)
    if (held != null) held
    else {
      val t = Transcoder(writer, reader, maxSchemaText)
      MarshalContext.keep(transcoders, transcoderBytes, key, t, t.size)
      t
    }
  }

  /** Reads a message in msgpack that was written under the schema hash `writer` (64 hex digits) as the codec's
    * message: as it is when the hash is the codec's, and otherwise transcoded from the writer's schema, which the
    * context looks for as schema does (spec section 10). A writer's hash nothing resolves is refused with an
    * UnknownSchemaException, or with UnknownSchema.Pass answered Undecoded. The message is held to this context's
    * maxDepth, as it is written and as it is transcoded.
    */
  def decodeFrom[T](codec: Codec[T], writer: String, bytes: Array[Byte]): Decoded[T] = {
    seen(writer)
    val limit = maxDepth
    if (writer == codec.schema) Decoded.Message(codec.decode(bytes, limit))
    else {
      val reader =
        try own(codec)
        catch { case e: EncodeException => throw new EncodeException(s"${codec.name}: written under the schema $writer, and this program cannot read another schema: ${e.getMessage}") }
      find(writer, Array.emptyByteArray) match {
        case (Some(ws), _) =>
          val t =
            try transcoder(ws, reader)
            catch { case e: EncodeException => throw new EncodeException(s"${codec.name}: written under the schema $writer, which this program cannot read: ${e.getMessage}") }
          Decoded.Message(codec.decode(Encode.at(codec.name)(t.transcode(bytes, limit)), limit))
        case (None, failure) =>
          if (config.unknown == UnknownSchema.Pass) Decoded.Undecoded(writer, bytes)
          else throw new UnknownSchemaException(codec.name, writer, failure)
      }
    }
  }
}

object MarshalContext {

  /** Bounds the schemas a process keeps from descriptors that callers send with their calls, which are untrusted
    * input. Past it a sent descriptor is compiled for the call and not kept.
    */
  val maxSentSchemas = 4096

  /** Bounds them by their size too (Schema.size), and the transcoders by theirs: 4,096 of the largest would be gigabytes. */
  private[encode] val maxSentBytes: Long = 8 << 20

  /** Keeps a value in a cache of maxSentSchemas and maxSentBytes, when there is room for it. */
  private def keep[K, V](cache: ConcurrentHashMap[K, V], bytes: AtomicLong, key: K, value: V, size: Long): Unit =
    if (cache.size < maxSentSchemas) {
      // counted before the value is kept, so threads that keep at once do not pass the bound together
      if (bytes.addAndGet(size) > maxSentBytes || cache.putIfAbsent(key, value) != null) bytes.addAndGet(-size)
    }

  /** How many schemas and transcoders a context keeps for callers. */
  private[encode] def kept(m: MarshalContext): (Int, Int) = (m.sent.size, m.transcoders.size)

  /** The process's MarshalContext, shared by everything in the process that reads or writes messages. */
  val shared: MarshalContext = new MarshalContext()

  private final class Registration {
    val done = new CountDownLatch(1)
    val failure = new AtomicReference[Option[String]](None)
    val failedAt = new AtomicReference[Option[Long]](None) // System.nanoTime() when the registry failed
  }

  /** f run on a virtual thread, and Left when f throws or takes longer than `timeout` (the thread is then
    * interrupted).
    */
  private def within[A](timeout: java.time.Duration)(f: => Either[String, A]): Either[String, A] = {
    val result = new AtomicReference[Either[String, A]]()
    val t = Thread.ofVirtual().start { () =>
      result.set(try f catch { case e: Throwable => Left(String.valueOf(e.getMessage)) })
    }
    if (t.join(timeout)) result.get
    else {
      t.interrupt()
      Left(s"did not answer within ${timeout.toMillis} ms")
    }
  }
}
