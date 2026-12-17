package com.example.support.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.support.orders.OrdersService;
import dev.blackmarlin.ai.Agent;
import dev.blackmarlin.ai.FakeChatModel;
import dev.blackmarlin.ai.Part;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SupportAgentTest {

    @Test
    void looksUpTheOrderBeforeAnswering() {
        var model = FakeChatModel.scripted(
            FakeChatModel.callTool("order_status", Map.of("orderId", OrdersService.SAMPLE_ID.toString())),
            FakeChatModel.reply("Your order has shipped with DHL."));
        Agent agent = SupportModule.supportAgent(model, new OrderTools(new OrdersService()));

        var result = agent.run("Where is my order " + OrdersService.SAMPLE_ID + "?");

        assertEquals("Your order has shipped with DHL.", result.text());
        assertEquals(2, result.steps());
        var toolResult = assertInstanceOf(Part.ToolResult.class, model.requests().get(1).lastMessage().parts().getFirst());
        assertTrue(toolResult.content().contains("SHIPPED"));
    }
}
