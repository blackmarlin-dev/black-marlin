package com.example.support.ai;

import dev.blackmarlin.ai.FakeChatModel;
import dev.blackmarlin.ai.Part;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A scripted model for offline demos: looks up any order ID in the question, then reports it. */
final class DemoModel {

    private static final Pattern UUID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private DemoModel() {
    }

    static FakeChatModel create() {
        return FakeChatModel.of(request -> {
            var last = request.lastMessage();
            for (Part part : last.parts()) {
                if (part instanceof Part.ToolResult result) {
                    return FakeChatModel.reply(result.isError()
                        ? "I couldn't find that order: " + result.content()
                        : "Here's the latest on your order: " + result.content());
                }
            }
            Matcher id = UUID.matcher(last.text());
            if (id.find()) {
                return FakeChatModel.callTool("order_status", Map.of("orderId", id.group()));
            }
            return FakeChatModel.reply("(Demo model) Ask about an order by its ID, for example 5b1f6c2e-0d4a-4f8e-9c1b-7a2d3e4f5a60.");
        });
    }
}
