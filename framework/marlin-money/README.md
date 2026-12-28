# marlin-money

`Money` and `Currency` for Black Marlin apps (ADR 0083): amounts that keep their currency and
scale, string amounts in JSON, and money checks for request bodies. Add it with
`marlin add money`; the guide is the [Money and currency](../../docs-site/docs/techniques/money.md)
page.

## The ISO 4217 table

`IsoCurrencies.java` lists the 154 ISO 4217 currencies countries use, with their numeric codes,
minor units and English names. It's generated from the JDK 25.0.5 copy of the ISO table by
`tools/IsoTable.java`, and checked in so the table is readable and doesn't change with the JDK
a build happens to run on. Regenerate it when a JDK brings an ISO amendment:

```bash
java framework/marlin-money/tools/IsoTable.java \
  > framework/marlin-money/src/main/java/dev/blackmarlin/money/IsoCurrencies.java
```

Then update the JDK version above and say what changed in the CHANGELOG.
