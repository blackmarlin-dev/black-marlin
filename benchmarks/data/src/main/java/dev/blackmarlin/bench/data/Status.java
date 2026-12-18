package dev.blackmarlin.bench.data;

/** Order statuses. Reads use PAID; writes during the run use DRAFT, so they don't change what reads return. */
public enum Status { NEW, PAID, SHIPPED, CANCELLED, DRAFT }
