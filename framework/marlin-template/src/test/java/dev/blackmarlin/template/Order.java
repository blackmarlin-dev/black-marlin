package dev.blackmarlin.template;

import java.util.List;

/** A model type the test templates read. */
public record Order(String number, int total, List<String> items) {
}
