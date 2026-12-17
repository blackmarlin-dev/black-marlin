package com.example.hello.users;

import java.util.UUID;

public record User(UUID id, String name, String email) {
}
