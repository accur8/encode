package io.accur8.encode;

import static io.accur8.encode.Testing.*;
import static org.junit.jupiter.api.Assertions.*;

import io.accur8.encode.Descriptor.Declared;
import io.accur8.encode.Descriptor.Field;
import io.accur8.encode.Descriptor.RecordShape;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The forms of a Num, a Timestamp, a Duration and a Str that the vectors do not reach: the cases of the Go library's
 * prims_test.go, held here to the same bytes and text.
 */
class PrimsTest {

  @Test
  void aNumsBytesAndTextEachReadBackToTheSameCoefficientAndScale() {
    String[][] cases = {
        {"0", "920000"}, {"12.50", "92cd04e202"}, {"1.5", "920f01"}, {"1.50", "92cc9602"}, {"-0.001", "92ff03"},
        {"9223372036854775807", "92d37fffffffffffffff00"}, {"-9223372036854775808", "92d3800000000000000000"},
        {"9223372036854775808", "92c40900800000000000000000"}, {"-9223372036854775809", "92c409ff7fffffffffffffff00"},
        {"18446744073709551616.5", "92c4090a000000000000000501"}, {"-18446744073709551616", "92c409ff000000000000000000"}};
    for (var c : cases) {
      BigDecimal n = Prims.parseNum(c[0]);
      assertEquals(c[1], hex(packed(w -> w.num(n))), c[0]);
      assertEquals(c[0], Prims.numText(n));
      var r = new Reader(unhex(c[1]));
      assertEquals(n, r.num(), c[0]); // BigDecimal.equals holds the scale too
      r.done();
      assertEquals(n, json(c[0]).num());
    }
  }

  @Test
  void aNumWhosePlainNotationWouldNotHoldTheScaleIsWrittenWithAnExponent() {
    String[][] cases = {
        {"1e3", "1E+3"}, {"1.5E-3", "0.0015"}, {"-2e0", "-2"}, {"15e2", "1.5E+3"}, {"0.000001", "0.000001"}, {"0.0000001", "1E-7"},
        {"-1.25e-9", "-1.25E-9"}, {"0e5", "0E+5"}, {"0.00", "0.00"}, {"1E-999999999", "1E-999999999"}, {"1e999999999", "1E+999999999"},
        {"-9223372036854775808e1", "-9.223372036854775808E+19"}};
    for (var c : cases) {
      BigDecimal n = json(c[0]).num();
      assertEquals(c[1], Prims.numText(n), c[0]);
      assertEquals(n, json(c[1]).num(), c[1]);
      assertEquals(n, new Reader(packed(w -> w.num(n))).num(), c[0]);
    }
    // No count of digits is refused.
    String text = "-" + "7".repeat(5000) + "." + "3".repeat(5000);
    BigDecimal n = json(text).num();
    assertEquals(text, Prims.numText(n));
    assertEquals(text, Prims.numText(new Reader(packed(w -> w.num(n))).num()));
  }

  @Test
  void whatAReaderDoesNotTakeAsANum() {
    Map.of(
        "a431322e35", "expected a Num: an array of the coefficient and the scale", "9100", "the array of 1 at byte 0 is not a Num",
        "92c4010500", "are not a Num's coefficient", "92c40900000000000000000100", "are not a Num's coefficient",
        "92c409ffffffffffffffffff00", "are not a Num's coefficient", "9201d30000000080000000", "is past what a scale holds",
        "9201a130", "expected an integer").forEach((raw, want) -> refusedWith(raw, want, () -> new Reader(unhex(raw)).num()));
    Map.of(
        "\"1.5\"", "expected a number and found a string", "01", "is not a Num", "1.", "is not a Num",
        "1e2147483649", "is past what a scale holds", "1e99999999999999999999", "is past what a scale holds")
        .forEach((text, want) -> refusedWith(text, want, () -> json(text).num()));
  }

  @Test
  void aTimestampAndADurationFinerThanAMillisecondAreCut() {
    Map.of(
        "\"2026-10-26T14:30:00.1239Z\"", "2026-10-26T14:30:00.123Z", "\"2026-10-26T16:30:00.999999999+02:00\"", "2026-10-26T14:30:00.999Z",
        "\"1969-12-31T23:59:59.9999Z\"", "1969-12-31T23:59:59.999Z", "\"2026-10-26T14:30:00Z\"", "2026-10-26T14:30:00.000Z",
        "\"2026-10-26T14:30:00.12345678901234Z\"", "2026-10-26T14:30:00.123Z")
        .forEach((text, want) -> assertEquals(want, Prims.timestampText(json(text).timestamp()), text));
    Map.of("\"0.5 ms\"", 0L, "\"1.0009 s\"", 1000L, "1.9", 1L, "-1.9", -1L, "\"165.1 s\"", 165100L, "2.5e2", 250L, "\"0.5 m\"", 30000L)
        .forEach((text, want) -> assertEquals(want, json(text).duration().toMillis(), text));
    for (String text : List.of("\"yesterday\"", "\"2026-10-26 14:30:00Z\"", "\"2026-10-26T14:30Z\"", "\"2026-13-26T14:30:00Z\"", "5"))
      refusedWith(text, "Timestamp", () -> json(text).timestamp());
  }

  @Test
  void aDurationsText() {
    Map.of(0L, "0 s", 7200000L, "2 h", 5400000L, "90 m", 45000L, "45 s", 165100L, "165.1 s", 250L, "250 ms", -1500L, "-1.5 s", -250L, "-250 ms",
        1001L, "1.001 s").forEach((ms, want) -> {
          assertEquals(want, Prims.durationText(Duration.ofMillis(ms)));
          assertEquals(ms, Prims.parseDuration(want).toMillis());
        });
    for (String text : List.of("5", "5 d", "x s", "", "9223372036855 s", "1e40 s"))
      refusedWith(text, "Duration", () -> Prims.parseDuration(text));
    assertEquals(Prims.MAX_DURATION_MILLIS, Prims.parseDuration(Prims.MAX_DURATION_MILLIS + " ms").toMillis());
    refusedWith("true", "expected a Duration: text like", () -> json("true").duration());
    refusedWith("1e40", "is not a number of milliseconds a Duration holds", () -> json("1e40").duration());
  }

  @Test
  void aTimestampsDateAndTimeAreHeldToTheCalendar() {
    Map.of(
        "2024-02-29T00:00:00Z", "2024-02-29T00:00:00.000Z", "2000-02-29T23:59:59.5-23:59", "2000-03-01T23:58:59.500Z",
        "0001-01-01T00:00:00Z", "0001-01-01T00:00:00.000Z", "9999-12-31T23:59:59.999Z", "9999-12-31T23:59:59.999Z",
        "1970-01-01T00:00:00+00:00", "1970-01-01T00:00:00.000Z", " 2026-10-26T14:30:00Z ", "2026-10-26T14:30:00.000Z").forEach((text, want) -> {
          Instant t = Prims.parseTimestamp(text).orElseThrow();
          assertEquals(want, Prims.timestampText(t), text);
          assertEquals(OffsetDateTime.parse(want).toInstant(), t, text + " against java.time");
        });
    for (String text : List.of("2023-02-29T00:00:00Z", "1900-02-29T00:00:00Z", "2026-04-31T00:00:00Z", "2026-00-10T00:00:00Z",
        "2026-10-26T24:00:00Z", "2026-10-26T14:60:00Z", "2026-10-26T14:30:60Z", "2026-10-26T14:30:00", "2026-10-26T14:30:00.Z",
        "2026-10-26T14:30:00+0200", "2026-10-26T14:30:00+24:00", "2026-10-26t14:30:00z", "26-10-26T14:30:00Z", "2026-10-26T14:30:00Zx",
        "2026-10-26T14:30:00.12345", "2026-10-26T14:30:00.1+02"))
      assertEquals(Optional.empty(), Prims.parseTimestamp(text), text);
    // every day of four hundred years is written and read back
    for (long day = -200L * 366; day < 200L * 366; day++) {
      Instant t = Instant.ofEpochMilli(day * 86400000L + 43200123L);
      String text = Prims.timestampText(t);
      assertEquals(DateTimeFormatter.ISO_INSTANT.format(t), text);
      assertEquals(Optional.of(t), Prims.parseTimestamp(text));
    }
  }

  @Test
  void aTimestampOutsideTheYearsIsRefusedNamingTheField() {
    Instant first = Instant.ofEpochMilli(Prims.MIN_TIMESTAMP_MILLIS);
    Instant last = Instant.ofEpochMilli(Prims.MAX_TIMESTAMP_MILLIS);
    assertEquals("0000-01-01T00:00:00.000Z", Prims.timestampText(first));
    assertEquals("9999-12-31T23:59:59.999Z", Prims.timestampText(last.plusNanos(999999)));
    for (Instant t : List.of(first.minusMillis(1), last.plusMillis(1), first.minusNanos(1), Instant.MIN, Instant.MAX)) {
      refusedWith(t + " in JSON", "outside the years 0000 to 9999", () -> new JsonWriter().timestamp(t));
      refusedWith(t + " in msgpack", "outside the years 0000 to 9999", () -> new Writer().timestamp(t));
    }
    refused("an offset past the year 9999", "the Timestamp \"9999-12-31T23:30:00-01:00\" at byte 0 is outside the years 0000 to 9999",
        () -> json("\"9999-12-31T23:30:00-01:00\"").timestamp());
    Schema s = Schema.compile(new Descriptor(
        List.of(new Declared("Order", new RecordShape(new Field("placed", Type.TIMESTAMP)))), new Type.Named("Order")));
    var tooLate = new RecordValue((Object) last.plusMillis(1));
    refusedWith("a Schema's msgpack", "Order.placed: the Timestamp", () -> s.encode(tooLate));
    refusedWith("a Schema's JSON", "Order.placed: the Timestamp", () -> s.encodeJson(tooLate));
  }

  @Test
  void anIntInEveryMsgpackWidthAndWhatIsNotAnInt() {
    Object[][] cases = {
        {0L, "00"}, {127L, "7f"}, {-32L, "e0"}, {128L, "cc80"}, {255L, "ccff"}, {256L, "cd0100"}, {65536L, "ce00010000"},
        {4294967296L, "d30000000100000000"}, {-33L, "d0df"}, {-129L, "d1ff7f"}, {-32769L, "d2ffff7fff"},
        {Long.MIN_VALUE, "d38000000000000000"}, {Long.MAX_VALUE, "d37fffffffffffffff"}};
    for (var c : cases) assertEquals(c[1], hex(packed(w -> w.integer((Long) c[0]))));
    assertEquals(Long.MAX_VALUE, new Reader(unhex("cf7fffffffffffffff")).integer());
    Map.of("0", 0L, "-0", 0L, "-17", -17L, "999999999999999999", 999999999999999999L, "1000000000000000000", 1000000000000000000L,
        "9223372036854775807", Long.MAX_VALUE, "-9223372036854775808", Long.MIN_VALUE)
        .forEach((text, want) -> assertEquals(want, json(text).integer(), text));
    for (String text : List.of("1e3", "-", "1.5", "9223372036854775808")) refusedWith(text, "is not an Int", () -> json(text).integer());
  }

  @Test
  void whatIsAndIsNotJson() {
    for (String text : List.of("null", " [1, {\"a\": [true, false, null]}, \"x\\u00e9\", -0.5e+10] ", "{}", "[]", "{\"a\":{\"b\":[[]]}}", "0", "\"\""))
      assertTrue(Prims.isJson(text), text);
    for (String text : List.of("", "[1,]", "{\"a\":1,}", "{a:1}", "01", "1.", "[1 2]", "\"a", "nul", "[1]]", "{\"a\"}", "\"\\x\"", "1 2", "-", "\"\\u00g0\""))
      assertFalse(Prims.isJson(text), text);
    // nesting is not held on the thread's stack
    assertTrue(Prims.isJson("[".repeat(100000) + "]".repeat(100000)));
  }

  @Test
  void everyDateIsWrittenAsTextAndReadBackAndTheDaysEitherSideRefused() {
    for (long days = Prims.MIN_DATE_DAYS; days <= Prims.MAX_DATE_DAYS; days++) {
      LocalDate d = Prims.dateOfDays(days);
      assertEquals(d, Prims.parseDate(Prims.dateText(d)));
    }
    assertEquals("0000-01-01", Prims.dateText(Prims.dateOfDays(Prims.MIN_DATE_DAYS)));
    assertEquals("9999-12-31", Prims.dateText(Prims.dateOfDays(Prims.MAX_DATE_DAYS)));
    String want = "outside the years 0000 to 9999";
    refusedWith("a day before", want, () -> Prims.dateOfDays(Prims.MIN_DATE_DAYS - 1));
    refusedWith("a day after", want, () -> Prims.dateOfDays(Prims.MAX_DATE_DAYS + 1));
    refusedWith("the year 10000", want, () -> new Writer().date(LocalDate.of(10000, 1, 1)));
    refusedWith("the year -1", want, () -> new JsonWriter().date(LocalDate.of(-1, 12, 31)));
  }

  @Test
  void aTime() {
    LocalTime t = LocalTime.of(14, 30, 0, 120999999);
    assertEquals("ce031c82b8", hex(packed(w -> w.time(t))));
    assertEquals("14:30:00.120", Prims.timeText(t));
    assertEquals(LocalTime.of(14, 30), Prims.parseTime("14:30:00"));
    assertEquals(LocalTime.of(14, 30, 0, 100_000_000), Prims.parseTime("14:30:00.1"));
    assertEquals(LocalTime.of(14, 30, 0, 123_000_000), Prims.parseTime("14:30:00.12399"));
    for (String text : List.of("", "14:30", "14:30:00.", "14:30:00,1", "24:00:00", "14:60:00", "14:30:60", "14-30-00", "14:30:00.1x", "14:30:00Z", " 14:30:00"))
      refused(text, "a Time is written 14:30:00.000, not \"" + text + "\"", () -> Prims.parseTime(text));
  }

  @Test
  void aMoney() {
    refusedWith("usd", "is not three upper-case letters", () -> new Money(new BigDecimal("12.50"), "usd"));
    refusedWith("no currency", "is not three upper-case letters", () -> new Money(new BigDecimal("12.50"), ""));
    Map.of("12.50 USD", "12.50 USD", "1e3 JPY", "1E+3 JPY", "-0.0000001 EUR", "-1E-7 EUR", "1250E-2 USD", "12.50 USD")
        .forEach((text, want) -> assertEquals(want, Prims.parseMoney(text).toString()));
  }
}
