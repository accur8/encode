// The types of the model that are not a type of the TypeScript language, and the rules of their text
// (spec/README.md, sections 3 and 4):
//
//   Int        number where a number holds the Int exactly, and bigint for every Int: an Int is 64 bits
//   Num        Num: a coefficient and a scale, both held, so 1.5 and 1.50 are two Nums that are equal as numbers
//   Bytes      Uint8Array
//   Timestamp  Date, which is to the millisecond
//   Duration   a number of milliseconds
//   Json       Json: any JSON value, held as the value's text
//   Date       PlainDate: a day from 0000-01-01 to 9999-12-31
//   Time       PlainTime: a time of day to the millisecond
//   Money      Money: an amount, a Num, and a currency's code

/** EncodeError is every error of this library: a message that is refused, or a value a writer cannot write. The
 * message says where: the record, then the fields down to the value.
 */
export class EncodeError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "EncodeError";
  }

  /** The same error, met at `where`. */
  at(where: string): EncodeError {
    return new EncodeError(where + ": " + this.message);
  }
}

/** Runs read, and gives an EncodeError read throws the place `where`. */
export function at<T>(where: string, read: () => T): T {
  try {
    return read();
  } catch (e) {
    throw placed(e, where);
  }
}

/** What to throw for e, caught at `where`: an EncodeError says the place. For code that calls itself for each level of a
 * message, where the two calls of `at` at each level would take the call stack.
 */
export function placed(e: unknown, where: string): unknown {
  return e instanceof EncodeError ? e.at(where) : e;
}

/** Json is any JSON value, held as the value's text. */
export class Json {
  constructor(readonly text: string) {}
}

/** Whether text is a decimal number as JSON writes one: an optional minus, digits with no leading zero, an
 * optional fraction, an optional exponent.
 */
export function isNum(text: string): boolean {
  return /^-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?$/.test(text);
}

const INT32_MAX = 2147483647;
const INT32_MIN = -2147483648;

/** How far from zero the scale of a Num a reader takes may be, each way, in every library (spec/README.md, section 1).
 * A Num printed in plain notation has as many digits as its scale, and one compared or added is brought to the other's
 * scale, so a few bytes with a large scale are gigabytes to whoever works with them. 1,000 is what PostgreSQL lets a
 * column declare, and is past the shortest decimal of any float64.
 */
export const MAX_SCALE = 1000;

/** Num is a decimal, exact: a coefficient and a scale. 12.50 is the coefficient 1250 and the scale 2. */
export class Num {
  constructor(readonly coefficient: bigint, readonly scale: number) {
    if (!Number.isInteger(scale) || scale > INT32_MAX || scale < INT32_MIN) throw new EncodeError(`the scale ${scale} is past what a scale holds, 32 bits`);
  }

  /** The Num of a decimal's text, as JSON writes a number: "-12.50", "1.5E+3". */
  static parse(text: string): Num {
    if (!isNum(text)) throw new EncodeError(`"${text}" is not a Num: a Num is written like -12.50`);
    let mantissa = text;
    let scale = 0n;
    const e = text.search(/[eE]/);
    if (e >= 0) {
      const exponent = BigInt(text.slice(e + 1));
      if (BigInt.asIntN(64, exponent) !== exponent) throw new EncodeError(`a Num's exponent is past the limit of a scale, ${MAX_SCALE}`);
      scale = -exponent;
      mantissa = text.slice(0, e);
    }
    const point = mantissa.indexOf(".");
    if (point >= 0) {
      scale += BigInt(mantissa.length - point - 1);
      mantissa = mantissa.slice(0, point) + mantissa.slice(point + 1);
    }
    if (scale > MAX_SCALE || scale < -MAX_SCALE) throw new EncodeError(`a Num's scale ${scale} is past the limit of ${MAX_SCALE}`);
    return new Num(BigInt(mantissa), Number(scale));
  }

  /** The Num as a number that reads back to the same coefficient and scale. The number is in plain notation,
   * the scale's digits after the point (12.50), when the scale is zero or more and the number has at most six
   * zeros after the point before the first digit; else with an exponent (1E+3, 1.5E-9).
   */
  toString(): string {
    const negative = this.coefficient < 0n;
    const digits = (negative ? -this.coefficient : this.coefficient).toString();
    const sign = negative ? "-" : "";
    if (this.scale === 0) return sign + digits;
    // exponent is the power of ten of the first digit.
    const exponent = digits.length - 1 - this.scale;
    if (this.scale > 0 && exponent >= -6) {
      const padded = digits.padStart(this.scale + 1, "0");
      return sign + padded.slice(0, padded.length - this.scale) + "." + padded.slice(padded.length - this.scale);
    }
    return sign + digits[0] + (digits.length > 1 ? "." + digits.slice(1) : "") + "E" + (exponent >= 0 ? "+" : "") + exponent;
  }

  /** Whether the two hold one coefficient and one scale. */
  equals(other: Num): boolean {
    return this.coefficient === other.coefficient && this.scale === other.scale;
  }
}

/** The largest number of milliseconds a Duration holds in every library: the Go library holds a Duration in
 * nanoseconds, in 64 bits.
 */
export const MAX_DURATION_MILLIS = 9223372036854;

/** amount times unit, in whole milliseconds, a part of a millisecond dropped; undefined when the product is
 * longer than a Duration holds. amount is a decimal's text (isNum) and unit is how many milliseconds one of the
 * amount's unit is.
 */
function millisOf(amount: string, unit: number): number | undefined {
  let mantissa = amount;
  let exponent = 0;
  const e = amount.search(/[eE]/);
  if (e >= 0) {
    const written = amount.slice(e + 1);
    if (written.replace(/^[+-]?0*/, "").length > 2) return undefined;
    exponent = Number(written);
    if (exponent > 30 || exponent < -30) return undefined;
    mantissa = amount.slice(0, e);
  }
  const point = mantissa.indexOf(".");
  if (point >= 0) {
    exponent -= mantissa.length - point - 1;
    mantissa = mantissa.slice(0, point) + mantissa.slice(point + 1);
  }
  if (mantissa.length > 60) return undefined;
  let value = BigInt(mantissa) * BigInt(unit);
  const scale = 10n ** BigInt(Math.abs(exponent));
  // A bigint's division drops the part of a millisecond toward zero.
  value = exponent >= 0 ? value * scale : value / scale;
  if (value > BigInt(MAX_DURATION_MILLIS) || value < -BigInt(MAX_DURATION_MILLIS)) return undefined;
  return Number(value);
}

/** The Duration, in milliseconds, of a number of milliseconds written as a JSON number, when a Duration holds
 * the number.
 */
export function durationOfNumber(text: string): number | undefined {
  return isNum(text) ? millisOf(text, 1) : undefined;
}

const durationUnits: Record<string, number> = { ms: 1, s: 1000, m: 60000, h: 3600000 };

/** A Duration as text that parseDuration reads back: a whole number of the largest of h, m and s that divides
 * the duration ("2 h", "90 m", "45 s"), else seconds with the milliseconds as decimals when the duration is a
 * second or more ("165.1 s"), else milliseconds ("250 ms"). Zero is "0 s".
 */
export function durationText(millis: number): string {
  const ms = Math.trunc(millis);
  if (ms === 0) return "0 s";
  if (ms % 3600000 === 0) return `${ms / 3600000} h`;
  if (ms % 60000 === 0) return `${ms / 60000} m`;
  if (ms % 1000 === 0) return `${ms / 1000} s`;
  const abs = Math.abs(ms);
  if (abs < 1000) return `${ms} ms`;
  const fraction = String(abs % 1000).padStart(3, "0").replace(/0+$/, "");
  return `${ms < 0 ? "-" : ""}${Math.trunc(abs / 1000)}.${fraction} s`;
}

/** A Duration written as text: a decimal amount, white space, and a unit (ms, s, m or h), like "165.1 s". The
 * answer is in milliseconds. The amount is exact, so 165.1 s is 165100 ms; a part of a millisecond is dropped.
 */
export function parseDuration(text: string): number {
  const parts = text.trim().split(/\s+/);
  if (parts.length !== 2 || parts[0] === "") throw new EncodeError(`a Duration is an amount and a unit (ms, s, m or h), like "165.1 s", not "${text}"`);
  const unit = Object.hasOwn(durationUnits, parts[1]!) ? durationUnits[parts[1]!] : undefined;
  if (unit === undefined) throw new EncodeError(`the Duration "${text}": the unit "${parts[1]}" is not one of ms, s, m or h`);
  if (!isNum(parts[0]!)) throw new EncodeError(`the Duration "${text}": the amount "${parts[0]}" is not a number`);
  const millis = millisOf(parts[0]!, unit);
  if (millis === undefined) throw new EncodeError(`the Duration "${text}" is longer than a Duration holds`);
  return millis;
}

/** The first and the last Date, in days since 1970-01-01. */
const MIN_DATE_DAYS = -719528; // 0000-01-01
const MAX_DATE_DAYS = 2932896; // 9999-12-31

/** The days since 1970-01-01 of a date of the calendar of today run back and forward without end. */
function daysOfCivil(year: number, month: number, day: number): number {
  const y = month <= 2 ? year - 1 : year;
  const era = Math.floor(y / 400);
  const yearOfEra = y - era * 400;
  const dayOfYear = Math.floor((153 * (month > 2 ? month - 3 : month + 9) + 2) / 5) + day - 1;
  return era * 146097 + yearOfEra * 365 + Math.floor(yearOfEra / 4) - Math.floor(yearOfEra / 100) + dayOfYear - 719468;
}

function daysInMonth(year: number, month: number): number {
  if (month === 2) return year % 4 === 0 && (year % 100 !== 0 || year % 400 === 0) ? 29 : 28;
  return month === 4 || month === 6 || month === 9 || month === 11 ? 30 : 31;
}

/** PlainDate is a Date of the model: a day of the Gregorian calendar, from 0000-01-01 to 9999-12-31, with no time
 * and no zone, held as the days since 1970-01-01. A PlainDate is made by of, ofDays or parse, which refuse any
 * other day, so every PlainDate is one a reader takes.
 */
export class PlainDate {
  private constructor(readonly days: number) {}

  /** The Date a count of days after 1970-01-01 is, before it when the count is below zero. */
  static ofDays(days: number): PlainDate {
    if (!Number.isInteger(days) || days < MIN_DATE_DAYS || days > MAX_DATE_DAYS) throw new EncodeError(`the Date of ${days} days is outside the years 0000 to 9999`);
    return new PlainDate(days);
  }

  /** The Date of a year, a month from 1 to 12 and a day of the month. A day the calendar does not have
   * (2026-02-30), or a year outside 0000 to 9999, is refused.
   */
  static of(year: number, month: number, day: number): PlainDate {
    if (!Number.isInteger(year) || !Number.isInteger(month) || !Number.isInteger(day) || year < 0 || year > 9999 || month < 1 || month > 12 || day < 1 || day > daysInMonth(year, month))
      throw new EncodeError(`the year ${year}, the month ${month} and the day ${day} are not a day from 0000-01-01 to 9999-12-31`);
    return new PlainDate(daysOfCivil(year, month, day));
  }

  /** A Date as the JSON form writes one: 2026-10-26, four digits of year, two of month, two of day. */
  static parse(text: string): PlainDate {
    const m = /^([0-9]{4})-([0-9]{2})-([0-9]{2})$/.exec(text);
    if (m !== null) {
      const year = Number(m[1]);
      const month = Number(m[2]);
      const day = Number(m[3]);
      if (month >= 1 && month <= 12 && day >= 1 && day <= daysInMonth(year, month)) return new PlainDate(daysOfCivil(year, month, day));
    }
    throw new EncodeError(`a Date is written 2026-10-26, not "${text}"`);
  }

  /** The year, the month from 1 to 12, and the day of the month. */
  get parts(): { year: number; month: number; day: number } {
    const z = this.days + 719468;
    const era = Math.floor(z / 146097);
    const dayOfEra = z - era * 146097;
    const yearOfEra = Math.floor((dayOfEra - Math.floor(dayOfEra / 1460) + Math.floor(dayOfEra / 36524) - Math.floor(dayOfEra / 146096)) / 365);
    const dayOfYear = dayOfEra - (365 * yearOfEra + Math.floor(yearOfEra / 4) - Math.floor(yearOfEra / 100));
    const mp = Math.floor((5 * dayOfYear + 2) / 153);
    const month = mp < 10 ? mp + 3 : mp - 9;
    return { year: yearOfEra + era * 400 + (month <= 2 ? 1 : 0), month, day: dayOfYear - Math.floor((153 * mp + 2) / 5) + 1 };
  }

  /** The Date as the JSON form writes it: 2026-10-26. */
  toString(): string {
    const { year, month, day } = this.parts;
    return String(year).padStart(4, "0") + "-" + TWO_DIGITS[month]! + "-" + TWO_DIGITS[day]!;
  }

  equals(other: PlainDate): boolean {
    return this.days === other.days;
  }
}

/** The milliseconds of a day: a Time is less. */
const DAY_MILLIS = 86400000;

/** PlainTime is a Time of the model: a time of day to the millisecond, from 00:00:00.000 to 23:59:59.999, with no
 * date and no zone, held as the milliseconds since midnight. A PlainTime is made by of, ofMillis or parse, which
 * refuse any other.
 */
export class PlainTime {
  private constructor(readonly millis: number) {}

  /** The Time a count of milliseconds after midnight is: 0 to 86399999, and any other is refused. */
  static ofMillis(millis: number): PlainTime {
    if (!Number.isInteger(millis) || millis < 0 || millis >= DAY_MILLIS) throw new EncodeError(`the Time of ${millis} ms is not a time of day: a Time is 0 to 86399999 ms`);
    return new PlainTime(millis);
  }

  /** The Time of an hour from 0 to 23, a minute and a second from 0 to 59, and a millisecond from 0 to 999. Any
   * other is refused: a Time has no leap second.
   */
  static of(hour: number, minute: number, second: number, milli = 0): PlainTime {
    const ok = [hour, minute, second, milli].every(Number.isInteger) && hour >= 0 && hour <= 23 && minute >= 0 && minute <= 59 && second >= 0 && second <= 59 && milli >= 0 && milli <= 999;
    if (!ok) throw new EncodeError(`the hour ${hour}, the minute ${minute}, the second ${second} and the millisecond ${milli} are not a time of day`);
    return new PlainTime(((hour * 60 + minute) * 60 + second) * 1000 + milli);
  }

  /** A Time as the JSON form writes one: 14:30:00.000. The point and the fraction may be left out, and the
   * fraction may have any number of digits: what is finer than a millisecond is dropped.
   */
  static parse(text: string): PlainTime {
    const m = /^([0-9]{2}):([0-9]{2}):([0-9]{2})(?:\.([0-9]+))?$/.exec(text);
    if (m !== null) {
      const hour = Number(m[1]);
      const minute = Number(m[2]);
      const second = Number(m[3]);
      const milli = m[4] === undefined ? 0 : Number((m[4] + "00").slice(0, 3));
      if (hour <= 23 && minute <= 59 && second <= 59) return new PlainTime(((hour * 60 + minute) * 60 + second) * 1000 + milli);
    }
    throw new EncodeError(`a Time is written 14:30:00.000, not "${text}"`);
  }

  /** The hour from 0 to 23, the minute, the second and the millisecond. */
  get parts(): { hour: number; minute: number; second: number; milli: number } {
    const ms = this.millis;
    return { hour: Math.floor(ms / 3600000), minute: Math.floor(ms / 60000) % 60, second: Math.floor(ms / 1000) % 60, milli: ms % 1000 };
  }

  /** The Time as the JSON form writes it: 14:30:00.000, three digits of milliseconds. */
  toString(): string {
    const { hour, minute, second, milli } = this.parts;
    return TWO_DIGITS[hour]! + ":" + TWO_DIGITS[minute]! + ":" + TWO_DIGITS[second]! + "." + String(milli).padStart(3, "0");
  }

  equals(other: PlainTime): boolean {
    return this.millis === other.millis;
  }
}

/** Whether code is a currency's code as a Money holds one: three upper-case letters, A to Z. */
export function isCurrency(code: string): boolean {
  return /^[A-Z]{3}$/.test(code);
}

/** Money is an amount in a currency. The amount is a Num, whose scale is held as a Num's is. The currency is a code
 * of three upper-case letters, A to Z, like USD: the form of an ISO 4217 code, which is not checked against the
 * list. A Money with any other currency is refused when it is made.
 */
export class Money {
  constructor(readonly amount: Num, readonly currency: string) {
    if (!isCurrency(currency)) throw new EncodeError(`the currency "${currency}" is not three upper-case letters, like USD`);
  }

  /** A Money as the JSON form writes one: an amount, one space, and the currency's code, like "12.50 USD". The
   * amount is read as a Num in JSON is, in either notation.
   */
  static parse(text: string): Money {
    const parts = text.split(" ");
    if (parts.length !== 2) throw new EncodeError(`a Money is an amount, a space and a currency code, like "12.50 USD", not "${text}"`);
    if (!isNum(parts[0]!)) throw new EncodeError(`the Money "${text}": the amount "${parts[0]}" is not a number`);
    if (!isCurrency(parts[1]!)) throw new EncodeError(`the Money "${text}": the currency "${parts[1]}" is not three upper-case letters, like USD`);
    let amount: Num;
    try {
      amount = Num.parse(parts[0]!);
    } catch (e) {
      throw e instanceof EncodeError ? new EncodeError(`the Money "${text}": ${e.message}`) : e;
    }
    return new Money(amount, parts[1]!);
  }

  /** The Money as the JSON form writes it: the amount as a Num is written, a space, the currency: "12.50 USD". */
  toString(): string {
    return this.amount.toString() + " " + this.currency;
  }

  equals(other: Money): boolean {
    return this.amount.equals(other.amount) && this.currency === other.currency;
  }
}

/** The first and the last millisecond of a Timestamp, 0000-01-01T00:00:00.000Z and 9999-12-31T23:59:59.999Z: the
 * instants a year of four digits writes. In msgpack and in JSON alike, a reader refuses a Timestamp outside them
 * and a writer refuses to write one.
 */
export const MIN_TIMESTAMP_MILLIS = -62167219200000;
export const MAX_TIMESTAMP_MILLIS = 253402300799999;

/** The milliseconds since 1970 of a Timestamp a writer writes; a Date that is not a time, or a Timestamp outside
 * the years 0000 to 9999, is refused.
 */
export function timestampWritten(t: Date): number {
  const ms = t.getTime();
  if (Number.isNaN(ms)) throw new EncodeError("the Date is not a time, and a Timestamp is one");
  if (ms < MIN_TIMESTAMP_MILLIS || ms > MAX_TIMESTAMP_MILLIS) throw new EncodeError(`the Timestamp ${t.toISOString()} is outside the years 0000 to 9999`);
  return ms;
}

/** A Timestamp as text: UTC, to the millisecond, "2026-10-26T14:30:00.000Z". A Timestamp outside the years 0000 to
 * 9999 is refused.
 */
export function timestampText(t: Date): string {
  const ms = timestampWritten(t);
  const days = Math.floor(ms / 86400000);
  const ofDay = ms - days * 86400000;
  // The date of a count of days since 1970, in the calendar of today run back and forward without end.
  const z = days + 719468;
  const era = Math.floor(z / 146097);
  const dayOfEra = z - era * 146097;
  const yearOfEra = Math.floor((dayOfEra - Math.floor(dayOfEra / 1460) + Math.floor(dayOfEra / 36524) - Math.floor(dayOfEra / 146096)) / 365);
  const dayOfYear = dayOfEra - (365 * yearOfEra + Math.floor(yearOfEra / 4) - Math.floor(yearOfEra / 100));
  const mp = Math.floor((5 * dayOfYear + 2) / 153);
  const month = mp < 10 ? mp + 3 : mp - 9;
  const year = yearOfEra + era * 400 + (month <= 2 ? 1 : 0);
  const day = dayOfYear - Math.floor((153 * mp + 2) / 5) + 1;
  const second = Math.floor(ofDay / 1000);
  const milli = ofDay - second * 1000;
  return (
    TWO_DIGITS[Math.floor(year / 100)]! + TWO_DIGITS[year % 100]! + "-" + TWO_DIGITS[month]! + "-" + TWO_DIGITS[day]! + "T" +
    TWO_DIGITS[Math.floor(second / 3600)]! + ":" + TWO_DIGITS[Math.floor(second / 60) % 60]! + ":" + TWO_DIGITS[second % 60]! + "." +
    (milli < 10 ? "00" : milli < 100 ? "0" : "") + milli + "Z"
  );
}

// "00" to "99"
const TWO_DIGITS: string[] = Array.from({ length: 100 }, (_, i) => String(i).padStart(2, "0"));

/** The milliseconds since 1970 of a Timestamp written in s from `from` up to `to`: a date, T, a time with
 * seconds, an optional fraction of any length, and Z or an offset (RFC 3339, the year in four digits). A part
 * finer than the millisecond is dropped. NaN when the text is not one.
 */
export function timestampMillis(s: string, from: number, to: number): number {
  if (to - from < 20) return NaN;
  // two digits at from + at, or -1
  const two = (at: number): number => {
    const hi = s.charCodeAt(from + at) - 48;
    const lo = s.charCodeAt(from + at + 1) - 48;
    return hi < 0 || hi > 9 || lo < 0 || lo > 9 ? -1 : hi * 10 + lo;
  };
  const century = two(0);
  const yearOfCentury = two(2);
  const month = two(5);
  const day = two(8);
  const hour = two(11);
  const minute = two(14);
  const second = two(17);
  if (century < 0 || yearOfCentury < 0 || s.charCodeAt(from + 4) !== 45 || s.charCodeAt(from + 7) !== 45 || s.charCodeAt(from + 10) !== 84 || s.charCodeAt(from + 13) !== 58 || s.charCodeAt(from + 16) !== 58) return NaN;
  const year = century * 100 + yearOfCentury;
  if (month < 1 || month > 12 || day < 1 || hour < 0 || hour > 23 || minute < 0 || minute > 59 || second < 0 || second > 59) return NaN;
  const leap = year % 4 === 0 && (year % 100 !== 0 || year % 400 === 0);
  const daysInMonth = month === 2 ? (leap ? 29 : 28) : month === 4 || month === 6 || month === 9 || month === 11 ? 30 : 31;
  if (day > daysInMonth) return NaN;
  let i = from + 19;
  let millis = 0;
  if (s.charCodeAt(i) === 46) {
    i++;
    let digits = 0;
    for (; i < to; i++) {
      const d = s.charCodeAt(i) - 48;
      if (d < 0 || d > 9) break;
      if (digits < 3) millis = millis * 10 + d;
      digits++;
    }
    if (digits === 0) return NaN;
    for (; digits < 3; digits++) millis *= 10;
  }
  let offset = 0;
  const zone = s.charCodeAt(i);
  if (i + 1 === to && zone === 90) {
    // Z: UTC
  } else if (i + 6 === to && (zone === 43 || zone === 45) && s.charCodeAt(i + 3) === 58) {
    const hours = two(i - from + 1);
    const minutes = two(i - from + 4);
    if (hours < 0 || hours > 23 || minutes < 0 || minutes > 59) return NaN;
    offset = (hours * 3600 + minutes * 60) * (zone === 45 ? -1 : 1);
  } else return NaN;
  // The count of days since 1970 of a date.
  const y = month <= 2 ? year - 1 : year;
  const era = Math.floor(y / 400);
  const yearOfEra = y - era * 400;
  const dayOfYear = Math.floor((153 * (month > 2 ? month - 3 : month + 9) + 2) / 5) + day - 1;
  const days = era * 146097 + (yearOfEra * 365 + Math.floor(yearOfEra / 4) - Math.floor(yearOfEra / 100) + dayOfYear) - 719468;
  return (days * 86400 + hour * 3600 + minute * 60 + second - offset) * 1000 + millis;
}

/** A Timestamp written as text, with any offset, space around the text allowed; undefined when the text is not
 * one, or is an instant, in UTC, outside the years 0000 to 9999. A part finer than the millisecond is dropped.
 */
export function parseTimestamp(text: string): Date | undefined {
  const trimmed = text.trim();
  const millis = timestampMillis(trimmed, 0, trimmed.length);
  return Number.isNaN(millis) || millis < MIN_TIMESTAMP_MILLIS || millis > MAX_TIMESTAMP_MILLIS ? undefined : new Date(millis);
}

function isSpace(c: number): boolean {
  return c === 32 || c === 9 || c === 10 || c === 13;
}

/** Where the JSON value that begins at s[from] ends, or -1 when the text from there is not one JSON value by
 * JSON's grammar. No space before the value is read. The value's nesting is held in a stack of its own, so a
 * value nested deep does not use the call stack. limit: how deep the value may nest; the answer for one that nests deeper
 * is -1.
 */
export function jsonEnd(s: string, from: number, limit = Infinity): number {
  const to = s.length;
  let i = from;
  const stack: boolean[] = []; // true: an object. false: an array.
  const space = (): void => {
    while (i < to && isSpace(s.charCodeAt(i))) i++;
  };
  const string = (): boolean => {
    if (s.charCodeAt(i) !== 34) return false;
    i++;
    while (i < to) {
      const c = s.charCodeAt(i);
      if (c === 34) {
        i++;
        return true;
      }
      if (c < 0x20) return false;
      if (c === 92) {
        i++;
        const e = s[i];
        if (e === "u") {
          if (!/^[0-9a-fA-F]{4}$/.test(s.slice(i + 1, i + 5))) return false;
          i += 4;
        } else if (e === undefined || !'"\\/bfnrt'.includes(e)) return false;
      }
      i++;
    }
    return false;
  };
  const number = /-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?/y;
  const word = (w: string): boolean => {
    if (!s.startsWith(w, i)) return false;
    i += w.length;
    return true;
  };
  // key reads an object's member name and the colon.
  const key = (): boolean => {
    space();
    if (!string()) return false;
    space();
    if (s[i] !== ":") return false;
    i++;
    return true;
  };
  for (;;) {
    // a value is next
    space();
    if (i >= to) return -1;
    let opened = false;
    const c = s[i];
    if (stack.length >= limit && (c === "{" || c === "[")) return -1;
    if (c === "{") {
      i++;
      space();
      if (s[i] === "}") i++;
      else {
        stack.push(true);
        if (!key()) return -1;
        opened = true;
      }
    } else if (c === "[") {
      i++;
      space();
      if (s[i] === "]") i++;
      else {
        stack.push(false);
        opened = true;
      }
    } else if (c === '"') {
      if (!string()) return -1;
    } else if (c === "t") {
      if (!word("true")) return -1;
    } else if (c === "f") {
      if (!word("false")) return -1;
    } else if (c === "n") {
      if (!word("null")) return -1;
    } else {
      number.lastIndex = i;
      if (!number.test(s)) return -1;
      i = number.lastIndex;
    }
    // a value has ended: close every container the value ends, up to the next value
    let more = opened;
    while (!more) {
      if (stack.length === 0) return i;
      space();
      if (i >= to) return -1;
      const d = s[i];
      const inObject = stack[stack.length - 1]!;
      if (d === ",") {
        i++;
        if (inObject && !key()) return -1;
        more = true;
      } else if (d === (inObject ? "}" : "]")) {
        i++;
        stack.pop();
      } else return -1;
    }
  }
}

/** Whether text is one JSON value, space around the value allowed. */
export function isJson(text: string): boolean {
  let from = 0;
  while (from < text.length && isSpace(text.charCodeAt(from))) from++;
  let end = jsonEnd(text, from);
  if (end < 0) return false;
  while (end < text.length && isSpace(text.charCodeAt(end))) end++;
  return end === text.length;
}

const BASE64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
const BASE64_OF = new Int8Array(128).fill(-1);
for (let i = 0; i < 64; i++) BASE64_OF[BASE64.charCodeAt(i)] = i;

/** Bytes as base64, the padding with it. */
export function base64(v: Uint8Array): string {
  let out = "";
  let i = 0;
  for (; i + 2 < v.length; i += 3) {
    const n = (v[i]! << 16) | (v[i + 1]! << 8) | v[i + 2]!;
    out += BASE64[n >> 18]! + BASE64[(n >> 12) & 63]! + BASE64[(n >> 6) & 63]! + BASE64[n & 63]!;
  }
  if (i + 1 === v.length) {
    const n = v[i]! << 16;
    out += BASE64[n >> 18]! + BASE64[(n >> 12) & 63]! + "==";
  } else if (i + 2 === v.length) {
    const n = (v[i]! << 16) | (v[i + 1]! << 8);
    out += BASE64[n >> 18]! + BASE64[(n >> 12) & 63]! + BASE64[(n >> 6) & 63]! + "=";
  }
  return out;
}

/** The bytes of base64 text written whole, the padding with it; undefined when the text is not base64. */
export function unbase64(text: string): Uint8Array | undefined {
  const n = text.length;
  if (n % 4 !== 0) return undefined;
  const padding = n === 0 ? 0 : text[n - 1] !== "=" ? 0 : text[n - 2] !== "=" ? 1 : 2;
  const out = new Uint8Array((n / 4) * 3 - padding);
  let p = 0;
  for (let i = 0; i < n; i += 4) {
    let bits = 0;
    const last = i + 4 === n;
    for (let k = 0; k < 4; k++) {
      const c = text.charCodeAt(i + k);
      const padded = last && k >= 4 - padding;
      const d = padded ? 0 : c < 128 ? BASE64_OF[c]! : -1;
      if (d < 0) return undefined;
      bits = (bits << 6) | d;
    }
    out[p++] = bits >> 16;
    if (!(last && padding === 2)) out[p++] = (bits >> 8) & 0xff;
    if (!(last && padding >= 1)) out[p++] = bits & 0xff;
  }
  return out;
}
