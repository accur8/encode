package io.accur8.encode;

import static io.accur8.encode.Schema.lower;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Checks a Descriptor and makes the Nodes of its types: Schema.compile. */
final class Compiler {
  private record Default(Node.Field field, String text, String path) {}

  private record Named(String name, Node node) {}

  private final Descriptor d;
  private final Map<String, Descriptor.Declared> declared = new HashMap<>();
  private final Map<String, Node> nodes = new HashMap<>();
  // the types over a carrier being resolved, to refuse one that is over itself
  private final Set<String> resolving = new HashSet<>();
  private final List<Default> defaults = new ArrayList<>();

  private final int maxText;
  // how many types are being compiled, each inside the one before
  private int open = 0;

  Compiler(Descriptor d, int maxText) {
    this.d = d;
    this.maxText = maxText;
  }

  private static final String NAME_RULE = "a name is a letter or _, then letters, digits and _";
  private static final String TYPE_NAME_RULE = "a type's name is a letter or _, then letters, digits and _ . $ -";
  // What a type's name may hold besides: checkpoint names a record of a program module.Record where two modules have the
  // record, and record$9 where the model gives it no name.
  private static final String TYPE_NAME_MARKS = ".$-";

  /**
   * Whether a field or a case may have the name, or a type with TYPE_NAME_MARKS: what the checkpoint language takes for
   * one. The canonical text
   * writes a name as it is, so one that held the text's own punctuation would give two schemas one text, and one hash
   * (spec/README.md, section 2).
   */
  private static boolean isName(String s, String marks) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '_' || i > 0 && (c >= '0' && c <= '9' || marks.indexOf(c) >= 0))) return false;
    }
    return !s.isEmpty();
  }

  Node root() {
    for (var t : d.types()) {
      if (t.name().isEmpty()) throw new EncodeException("the descriptor declares a type with no name");
      int bytes = TextWriter.utf8Length(t.name());
      if (bytes > Schema.MAX_TYPE_NAME)
        throw new EncodeException("the descriptor declares a type with a name of " + bytes + " bytes, and the limit is " + Schema.MAX_TYPE_NAME);
      if (!isName(t.name(), TYPE_NAME_MARKS))
        throw new EncodeException("the descriptor declares a type named \"" + t.name() + "\", which is not a name: " + TYPE_NAME_RULE);
      var other = declared.get(lower(t.name()));
      if (other != null) throw new EncodeException("the descriptor declares " + other.name() + " and " + t.name() + ", which are one name");
      if (Type.words().stream().anyMatch(t.name()::equalsIgnoreCase))
        throw new EncodeException("the descriptor declares " + t.name() + ", which is a type's own word");
      declared.put(lower(t.name()), t);
    }
    Node root = compile(d.root());
    // A default is read by the field's own type, which is whole only now. A default's size is the length of its text, one
    // for each field of each record in it, and the size of each default that fills a field of those records: a default
    // that fills another is held once and written each time, so the sizes can double from one default to the next.
    var room = new DefaultsRoom(maxText, "the schema's defaults are longer than the limit of %d, each record in them filled");
    for (var x : defaults) {
      long before = room.used();
      room.deepest = 0;
      try {
        byte[] b = x.text.getBytes(StandardCharsets.UTF_8);
        room.take(b.length);
        var r = new JsonReader(b, false, Schema.MAX_DESCRIPTOR_DEPTH);
        r.room = room;
        x.field.defaultValue = Values.readJson(x.field.type, r);
        r.done();
      } catch (EncodeException e) {
        if (room.passed()) throw room.error().at(x.path);
        throw room.tooDeep() ? room.tooDeepError().at(x.path) : e.at(x.path + ": the default " + x.text);
      }
      x.field.defaultSize = room.used() - before;
      x.field.defaultDepth = room.deepest;
    }
    return root;
  }

  /** The node of a type where the type is used. */
  private Node compile(Type t) {
    if (open == Schema.MAX_OPEN_TYPES) throw Schema.tooManyOpen();
    open++;
    Node n = compileType(t);
    open--;
    return n;
  }

  private Node compileType(Type t) {
    return switch (t) {
      case null -> throw new EncodeException("a type is missing");
      case Type.Scalar s -> {
        if (s == Type.Scalar.NULL) throw new EncodeException("Null is a type only as a member of a union");
        var n = new Node(Node.Kind.PRIM, s.word());
        n.prim = s;
        yield n;
      }
      case Type.List(Type of) -> {
        if (of == null) throw new EncodeException("a List with no type of element");
        Node elem = compile(of);
        var n = new Node(Node.Kind.LIST, "[" + elem.name + "]");
        n.elem = elem;
        yield n;
      }
      case Type.Map(Type k, Type v) -> {
        if (k == null || v == null) throw new EncodeException("a Map with no type of key or of value");
        Node key = compile(k);
        if (key.prim != Type.Scalar.STR && key.prim != Type.Scalar.INT) throw new EncodeException("a Map's key is Str or Int, not " + key.name);
        Node value = compile(v);
        var n = new Node(Node.Kind.MAP, "Map[" + key.name + ", " + value.name + "]");
        n.key = key;
        n.elem = value;
        yield n;
      }
      case Type.Union(List<Type> members) -> union(members);
      case Type.Named(String name) -> named(name);
    };
  }

  private Node union(List<Type> declaredMembers) {
    var members = new ArrayList<Named>();
    boolean nullable = false;
    String unnamed = "";
    var seen = new HashMap<String, String>();
    for (Type m : declaredMembers) {
      if (m == Type.Scalar.NULL) {
        if (nullable) throw new EncodeException("a union with Null twice");
        nullable = true;
        continue;
      }
      String name = switch (m) {
        case null -> throw new EncodeException("a type is missing");
        case Type.Union u -> throw new EncodeException("a union is a member of a union only through a declared type");
        // No name: good as the one type of T?, and refused below among other members.
        case Type.List l -> "";
        case Type.Map x -> "";
        case Type.Named(String n) -> declared.containsKey(lower(n)) ? declared.get(lower(n)).name() : n;
        case Type.Scalar s -> s.word();
      };
      Node n = compile(m);
      if (n.kind == Node.Kind.UNION || n.kind == Node.Kind.NULLABLE)
        throw new EncodeException("the member " + name + " of a union is itself a union");
      if (name.isEmpty()) unnamed = n.name;
      String other = seen.putIfAbsent(lower(name), name);
      if (other != null) throw new EncodeException("a union with the members " + other + " and " + name + ", which are one name");
      members.add(new Named(name, n));
    }
    if (members.isEmpty()) throw new EncodeException("a union with no member that is not Null");
    if (members.size() == 1) {
      if (!nullable) throw new EncodeException("a union of the one member " + members.getFirst().name);
      Node elem = members.getFirst().node;
      var n = new Node(Node.Kind.NULLABLE, elem.name + "?");
      n.elem = elem;
      return n;
    }
    if (!unnamed.isEmpty())
      throw new EncodeException(unnamed + " is a member of a union only through a declared type, which gives the member a name");
    members.sort(Comparator.comparing(m -> lower(m.name)));
    var names = members.stream().map(Named::name).toList();
    var u = new Node(Node.Kind.UNION, String.join(" | ", names));
    u.nullable = nullable;
    u.members = members.stream().map(Named::node).toArray(Node[]::new);
    u.memberNames = names;
    return u;
  }

  private Node named(String name) {
    String lower = lower(name);
    Node held = nodes.get(lower);
    if (held != null) return held;
    var decl = declared.get(lower);
    if (decl == null) throw new EncodeException("the descriptor names the type " + name + " and does not declare it");
    return switch (decl.is()) {
      case Descriptor.OverShape(Type carrier) -> {
        if (!resolving.add(lower)) throw new EncodeException("the type " + decl.name() + " is over itself");
        Node n;
        try {
          n = compile(carrier);
        } catch (EncodeException e) {
          throw e.at(decl.name());
        } finally {
          resolving.remove(lower);
        }
        // A union the model names is called by the name.
        if (n.kind == Node.Kind.UNION || n.kind == Node.Kind.NULLABLE) n = n.named(decl.name());
        nodes.put(lower, n);
        yield n;
      }
      case Descriptor.RecordShape(var fields) -> {
        var n = new Node(Node.Kind.RECORD, decl.name());
        nodes.put(lower, n);
        fields(n, fields);
        yield n;
      }
      case Descriptor.EnumShape(var cases) -> {
        var n = new Node(Node.Kind.ENUM, decl.name());
        nodes.put(lower, n);
        cases(n, cases);
        yield n;
      }
    };
  }

  private void cases(Node n, List<Descriptor.Case> cases) {
    if (cases.isEmpty()) throw new EncodeException(n.name + ": an enum with no case");
    var seen = new HashSet<String>();
    var built = new ArrayList<Named>();
    for (var k : cases) {
      if (k.name().isEmpty() || !seen.add(lower(k.name())))
        throw new EncodeException(n.name + ": the case \"" + k.name() + "\" is declared twice, or has no name");
      if (!isName(k.name(), "")) throw new EncodeException(n.name + ": the case \"" + k.name() + "\" is not a name: " + NAME_RULE);
      Node record = null;
      if (k.fields().isPresent()) {
        var fields = k.fields().get();
        if (fields.isEmpty()) throw new EncodeException(n.name + "." + k.name() + ": a case that has fields has one field at the least");
        record = new Node(Node.Kind.RECORD, n.name + "." + k.name());
        fields(record, fields);
        n.anyFields = true;
      }
      built.add(new Named(k.name(), record));
    }
    built.sort(Comparator.comparing(k -> lower(k.name)));
    n.caseNames = built.stream().map(Named::name).toList();
    n.caseRecords = built.stream().map(Named::node).toArray(Node[]::new);
  }

  private void fields(Node n, List<Descriptor.Field> fields) {
    var byLower = new HashMap<String, Integer>();
    n.fields = new Node.Field[fields.size()];
    for (int i = 0; i < n.fields.length; i++) {
      var f = fields.get(i);
      String lower = lower(f.name());
      if (f.name().isEmpty() || byLower.containsKey(lower))
        throw new EncodeException(n.name + ": the field \"" + f.name() + "\" is declared twice, or has no name");
      if (!isName(f.name(), "")) throw new EncodeException(n.name + ": the field \"" + f.name() + "\" is not a name: " + NAME_RULE);
      if (lower.equals("case")) throw new EncodeException(n.name + ": case is not a field's name");
      String path = n.name + "." + f.name();
      Node type;
      try {
        type = compile(f.type());
      } catch (EncodeException e) {
        throw e.at(path);
      }
      byLower.put(lower, i);
      var nf = new Node.Field(f.name(), lower, type);
      n.fields[i] = nf;
      if (f.defaultValue().isPresent()) {
        nf.hasDefault = true;
        defaults.add(new Default(nf, f.defaultValue().get().text(), path));
      }
    }
    // Every name is in byLower before the aliases, so an alias that is a later field's name is refused too.
    for (int i = 0; i < n.fields.length; i++) {
      var f = fields.get(i);
      var aliases = new ArrayList<String>();
      for (String a : f.aliases()) {
        String lower = lower(a);
        if (lower.equals("case")) throw new EncodeException(n.name + ": case is not a field's alias");
        if (a.isEmpty() || byLower.containsKey(lower))
          throw new EncodeException(n.name + ": the field " + f.name() + "'s alias \"" + a + "\" is already a name of a field of " + n.name + ", or is empty");
        byLower.put(lower, i);
        aliases.add(lower);
      }
      n.fields[i].aliases = List.copyOf(aliases);
    }
    n.byLower = Map.copyOf(byLower);
    n.wire = IntStream.range(0, n.fields.length).boxed().sorted(Comparator.comparing(i -> n.fields[i].lower)).mapToInt(i -> i).toArray();
    n.fieldList = fields.stream().map(Descriptor.Field::name).collect(Collectors.joining(", "));
  }
}
