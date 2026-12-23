package dev.blackmarlin.core.errors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** What exceptions answer (ADR 0051): the nearest class wins, a mapper beats a status on one class. */
class ErrorsTest {

    static class OrderProblem extends RuntimeException {
        OrderProblem(String message) {
            super(message);
        }
    }

    static class OrderNotFound extends OrderProblem {
        OrderNotFound(String message) {
            super(message);
        }
    }

    static class OrderGone extends OrderNotFound {
        OrderGone() {
            super(null);
        }
    }

    static class PaymentDeclined extends RuntimeException {
        final int retryAfter = 30;
    }

    @Test
    void aStatusAnswersForItsClassAndSubclassesWithTheMessageAsDetail() {
        Errors errors = new Errors();
        errors.status(OrderProblem.class, 409, "", "");
        errors.status(OrderNotFound.class, 404, "https://acme.dev/errors/order-not-found", "Order not found");

        ErrorAnswer answer = errors.answer(new OrderNotFound("No order 42.")).orElseThrow();
        assertEquals(404, answer.status());
        assertEquals("Order not found", answer.title());
        assertEquals("https://acme.dev/errors/order-not-found", answer.type());
        assertEquals("No order 42.", answer.detail());

        assertEquals(404, errors.answer(new OrderGone()).orElseThrow().status(), "the nearest annotated class wins");
        assertNull(errors.answer(new OrderGone()).orElseThrow().detail(), "no message, no detail");
        assertEquals(409, errors.answer(new OrderProblem("x")).orElseThrow().status());
        assertTrue(errors.answer(new IllegalStateException()).isEmpty());
    }

    @Test
    void aMapperBeatsAStatusOnTheSameClassButNotANearerOne() {
        Errors errors = new Errors();
        errors.status(OrderProblem.class, 409, "", "");
        errors.mapper(OrderProblem.class, e -> ErrorAnswer.status(422).title("Order problem").with("order", "42"));
        errors.status(OrderNotFound.class, 404, "", "");

        ErrorAnswer problem = errors.answer(new OrderProblem("Bad order.")).orElseThrow();
        assertEquals(422, problem.status());
        assertEquals(Map.of("order", "42"), problem.members());
        assertEquals("Bad order.", problem.detail());
        assertEquals(404, errors.answer(new OrderNotFound("x")).orElseThrow().status());
    }

    @Test
    void aMapperThatFailsLeavesItToTheDefaults() {
        Errors errors = new Errors();
        errors.mapper(PaymentDeclined.class, e -> {
            throw new IllegalStateException("mapper bug");
        });
        assertTrue(errors.answer(new PaymentDeclined()).isEmpty());
        Errors nulls = new Errors();
        nulls.mapper(PaymentDeclined.class, e -> null);
        assertTrue(nulls.answer(new PaymentDeclined()).isEmpty());
    }

    @Test
    void twoMapperClassesForOneExceptionAreRefused() {
        Errors errors = new Errors();
        ErrorMapper<PaymentDeclined> one = e -> ErrorAnswer.status(402);
        ErrorMapper<PaymentDeclined> two = e -> ErrorAnswer.status(400);
        errors.mapper(PaymentDeclined.class, one);
        errors.mapper(PaymentDeclined.class, one);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> errors.mapper(PaymentDeclined.class, two));
        assertTrue(e.getMessage().contains(" both answer for " + PaymentDeclined.class.getName() + ". Keep one of them"),
            e.getMessage());
    }

    @Test
    void notRetryableCoversSubclassesAndNothingElse() {
        Errors errors = new Errors();
        assertTrue(errors.retryable(new OrderNotFound("x")));
        errors.notRetryable(OrderNotFound.class);
        assertTrue(!errors.retryable(new OrderNotFound("x")));
        assertTrue(!errors.retryable(new OrderGone()), "subclasses aren't retried either");
        assertTrue(errors.retryable(new OrderProblem("x")), "superclasses still are");
        assertTrue(errors.retryable(new IllegalStateException()));
    }

    @Test
    void anAnswerIsAnErrorWithItsOwnMembers() {
        IllegalArgumentException status = assertThrows(IllegalArgumentException.class, () -> ErrorAnswer.status(302));
        assertEquals("An error answers a status from 400 to 599, not 302. Use a 4xx status for the caller's mistakes and a 5xx"
            + " status for the app's.", status.getMessage());
        IllegalArgumentException member = assertThrows(IllegalArgumentException.class,
            () -> ErrorAnswer.status(402).with("title", "x"));
        assertEquals("\"title\" is one of the problem's own members. Set it with title(...), or pick another name.",
            member.getMessage());
        ErrorAnswer answer = ErrorAnswer.status(402).title("Payment declined").with("retryAfter", 30).with("card", "visa");
        assertEquals(Map.of("retryAfter", 30, "card", "visa"), answer.members());
        assertEquals("[retryAfter, card]", answer.members().keySet().toString(), "in the order added");
    }
}
