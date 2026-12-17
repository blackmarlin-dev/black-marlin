package com.example.support.support;

import java.util.List;

public record AskResponse(String answer, int steps, List<String> toolsUsed) {
}
