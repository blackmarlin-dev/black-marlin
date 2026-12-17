package com.example.hello.users;

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.core.http.HttpStatusException;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Injectable
public class UsersService {

    private static final Logger log = LoggerFactory.getLogger(UsersService.class);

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
        if (repository.findByEmail(request.email()).isPresent()) {
            throw HttpStatusException.conflict("A user with email " + request.email() + " already exists");
        }
        User user = repository.save(new User(UUID.randomUUID(), request.name().trim(), request.email().trim()));
        log.atInfo().addKeyValue("id", user.id()).log("Created user {}", user.email());
        return user;
    }
}
