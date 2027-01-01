package io.accur8.encode;

import java.math.BigDecimal;

/**
 * An amount in a currency. The amount is a Num, whose scale is held as a Num's is. The currency is a code of three
 * upper-case letters, A to Z, like USD: the form of an ISO 4217 code, which is not checked against the list. A Money
 * with any other currency is refused when it is made.
 */
public record Money(BigDecimal amount, String currency) {

  public Money {
    if (!Prims.isCurrency(currency))
      throw new EncodeException("the currency \"" + currency + "\" is not three upper-case letters, like USD");
  }

  /** The Money as the JSON form writes it: the amount as a Num is written, a space, the currency: "12.50 USD". */
  @Override
  public String toString() {
    return Prims.numText(amount) + " " + currency;
  }
}
