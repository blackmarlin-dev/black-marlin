package dev.blackmarlin.money;

import java.math.BigDecimal;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.exc.MismatchedInputException;

/**
 * How {@link Money} and {@link Currency} read and write JSON. Jackson finds these through the
 * types' annotations; apps don't use them.
 *
 * <p>Money is {@code {"amount": "1250.00", "currency": "NGN"}}: the amount a string, so it can't
 * become a double on the way. Reading also accepts a number. With
 * {@code marlin.money.json: minor-units} the amount is a whole number of minor units instead,
 * {@code {"amount": 125000, "currency": "NGN"}}, for the whole app, so a client never sees both.
 */
public final class MoneyJson {

    /** How amounts are written: {@code decimal-string}, the default, or {@code minor-units}. */
    public enum Mode {
        /** {@code "1250.00"}. */
        DECIMAL_STRING,
        /** {@code 125000}. */
        MINOR_UNITS
    }

    private static volatile Mode mode = Mode.DECIMAL_STRING;

    private MoneyJson() {
    }

    /**
     * The app's mode, set from {@code marlin.money.json} as it starts.
     *
     * @return how amounts are written and read
     */
    public static Mode mode() {
        return mode;
    }

    /**
     * Sets how amounts are written and read; the app does this from {@code marlin.money.json}.
     *
     * @param value the mode
     */
    static void mode(Mode value) {
        mode = value;
    }

    /** Writes Money as {@code {"amount": "1250.00", "currency": "NGN"}}. */
    public static final class Writer extends ValueSerializer<Money> {

        @Override
        public void serialize(Money value, JsonGenerator out, SerializationContext context) throws JacksonException {
            out.writeStartObject();
            if (mode == Mode.MINOR_UNITS) {
                out.writeName("amount");
                out.writeNumber(value.amount().unscaledValue());
            } else {
                out.writeStringProperty("amount", value.amount().toPlainString());
            }
            out.writeStringProperty("currency", value.currency().code());
            out.writeEndObject();
        }
    }

    /**
     * Reads Money from an object, or from a bare amount when the field has
     * {@link InCurrency @InCurrency}.
     */
    public static final class Reader extends ValueDeserializer<Money> {

        private final Currency fixed;

        /** For Jackson, before it knows the property. */
        public Reader() {
            this(null);
        }

        private Reader(Currency fixed) {
            this.fixed = fixed;
        }

        @Override
        public ValueDeserializer<?> createContextual(DeserializationContext context, BeanProperty property) {
            InCurrency in = property == null ? null : property.getAnnotation(InCurrency.class);
            return in == null ? this : new Reader(Currency.of(in.value()));
        }

        @Override
        public Money deserialize(JsonParser in, DeserializationContext context) throws JacksonException {
            JsonToken token = in.currentToken();
            if (token == JsonToken.VALUE_STRING || token.isNumeric()) {
                if (fixed == null) {
                    throw mismatch(in, "must be an object with an amount and a currency, such as"
                        + " {\"amount\": \"1250.00\", \"currency\": \"NGN\"}");
                }
                return money(in, amount(in, token), fixed, "");
            }
            if (token != JsonToken.START_OBJECT) {
                throw mismatch(in, "must be an object with an amount and a currency, such as"
                    + " {\"amount\": \"1250.00\", \"currency\": \"NGN\"}");
            }
            Object amount = null;
            String code = null;
            for (String name = in.nextName(); name != null; name = in.nextName()) {
                JsonToken value = in.nextToken();
                switch (name) {
                    case "amount" -> amount = value == JsonToken.VALUE_NULL ? null : amount(in, value);
                    case "currency" -> {
                        if (value != JsonToken.VALUE_STRING && value != JsonToken.VALUE_NULL) {
                            throw mismatch(in, "currency must be a code such as \"NGN\"");
                        }
                        code = value == JsonToken.VALUE_NULL ? null : in.getString();
                    }
                    default -> in.skipChildren();
                }
            }
            if (amount == null) {
                throw mismatch(in, "amount is required");
            }
            Currency currency;
            if (code == null) {
                if (fixed == null) {
                    throw mismatch(in, "currency is required");
                }
                currency = fixed;
            } else {
                String sent = code;
                currency = Currency.find(sent).orElseThrow(() -> mismatch(in, "currency " + Currency.unknown(sent)));
                if (fixed != null && !fixed.equals(currency)) {
                    throw mismatch(in, "currency must be " + fixed + ", the currency this field takes; got " + currency);
                }
            }
            return money(in, amount, currency, "amount ");
        }

        /** The amount as sent: a BigDecimal from a string or number. */
        private static Object amount(JsonParser in, JsonToken token) throws JacksonException {
            if (token.isNumeric()) {
                return in.getDecimalValue();
            }
            if (token != JsonToken.VALUE_STRING) {
                throw mismatch(in, "amount must be a string such as \"1250.00\"");
            }
            String text = in.getString().strip();
            try {
                return new BigDecimal(text);
            } catch (NumberFormatException e) {
                throw mismatch(in, "amount must be a number such as \"1250.00\"; got \"" + text + "\"");
            }
        }

        private static Money money(JsonParser in, Object sent, Currency currency, String label) {
            BigDecimal amount = (BigDecimal) sent;
            if (mode == Mode.MINOR_UNITS) {
                if (amount.stripTrailingZeros().scale() > 0) {
                    throw mismatch(in, label + "must be a whole number of " + currency + " minor units, such as 125000;"
                        + " got " + amount.toPlainString());
                }
                return new Money(amount.movePointLeft(currency.scale()), currency);
            }
            int decimals = Math.max(amount.stripTrailingZeros().scale(), 0);
            if (decimals > currency.scale()) {
                throw mismatch(in, label + amount.toPlainString() + " has " + decimals + " decimals, but " + currency
                    + " has " + currency.scale());
            }
            return new Money(amount, currency);
        }
    }

    /** Writes a Currency as its code. */
    public static final class CurrencyWriter extends ValueSerializer<Currency> {

        @Override
        public void serialize(Currency value, JsonGenerator out, SerializationContext context) throws JacksonException {
            out.writeString(value.code());
        }
    }

    /** Reads a Currency from its code. */
    public static final class CurrencyReader extends ValueDeserializer<Currency> {

        @Override
        public Currency deserialize(JsonParser in, DeserializationContext context) throws JacksonException {
            if (in.currentToken() != JsonToken.VALUE_STRING) {
                throw mismatch(in, "must be a currency code such as \"NGN\"");
            }
            String code = in.getString();
            return Currency.find(code).orElseThrow(() -> mismatch(in, Currency.unknown(code)));
        }
    }

    /**
     * An error Marlin's JSON reports as {@code field: message}, a 400 for a request body. No
     * target type, so the message is kept as written.
     */
    private static MismatchedInputException mismatch(JsonParser in, String message) {
        return MismatchedInputException.from(in, (Class<?>) null, message);
    }
}
