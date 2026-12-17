package com.example.hello.users;

import dev.blackmarlin.annotations.Injectable;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Keeps users in memory so the example runs without a database. Swap in Db for real storage. */
@Injectable
public class UsersRepository {

    private final Map<UUID, User> users = new ConcurrentHashMap<>();

    public UsersRepository() {
        User ada = new User(UUID.fromString("7f8c3a52-1b2e-4c4d-9a6e-2f1d0b9c8e01"), "Ada Lovelace", "ada@example.com");
        users.put(ada.id(), ada);
    }

    public List<User> findAll() {
        return users.values().stream().sorted((a, b) -> a.name().compareToIgnoreCase(b.name())).toList();
    }

    public Optional<User> findById(UUID id) {
        return Optional.ofNullable(users.get(id));
    }

    public Optional<User> findByEmail(String email) {
        return users.values().stream().filter(u -> u.email().equalsIgnoreCase(email)).findFirst();
    }

    public User save(User user) {
        users.put(user.id(), user);
        return user;
    }
}
