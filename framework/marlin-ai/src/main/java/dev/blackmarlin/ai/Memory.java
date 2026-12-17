package dev.blackmarlin.ai;

import java.util.List;

/** Stores conversations between agent runs. In-memory in v1; a JDBC store is planned. */
public interface Memory {

    List<Message> load(String conversationId);

    void save(String conversationId, List<Message> messages);
}
