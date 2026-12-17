package com.example.support.support;

/** A customer question. Send the same conversationId to continue a conversation. */
public record AskRequest(String question, String conversationId) {
}
