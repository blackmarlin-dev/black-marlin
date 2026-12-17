package com.example.hello.users;

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.core.http.HttpStatusException;
import java.util.List;
import java.util.UUID;

@Injectable
public class UsersService {

    private final UsersRepository repository;

    public UsersService(UsersRepository repository) {
        this.repository = repository;
    }

    public List<User> findAll() {
        return repository.findAll();
    }

    public User findById(UUID id) {
        return repository.findById(id).orElseThrow(() -> HttpStatusException.notFound("User " + id + " not found"));
    }

    public User create(CreateUserRequest request) {
        if (request.name() == null || request.name().isBlank()) {
            throw HttpStatusException.badRequest("name is required");
        }
        if (request.email() == null || !request.email().contains("@")) {
            throw HttpStatusException.badRequest("email must be an email address");
        }
        if (repository.findByEmail(request.email()).isPresent()) {
            throw HttpStatusException.conflict("A user with email " + request.email() + " already exists");
        }
        return repository.save(new User(UUID.randomUUID(), request.name().trim(), request.email().trim()));
    }
}
