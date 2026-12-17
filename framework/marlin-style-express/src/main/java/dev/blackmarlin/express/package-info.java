/**
 * Express-style routing. <b>Planned: built after the NestJS style.</b>
 *
 * <p>The target API, which compiles to the same router, middleware chain and container as
 * {@code @Module} apps:
 *
 * <pre>{@code
 * void main() {
 *     var db = Db.builder().fromEnv().poolSize(10).build();
 *     var users = new UsersService(new UsersRepository(db));
 *
 *     Marlin.app()
 *         .use(requestLogger())
 *         .get("/users/{id}", ctx -> ctx.json(users.findById(ctx.pathParam("id", UUID.class))))
 *         .post("/users", ctx -> ctx.status(201).json(users.create(ctx.body(CreateUserRequest.class))))
 *         .listen(8080);
 * }
 * }</pre>
 *
 * <p>It will register through {@code MarlinApp.route(...)}, the same call generated module wiring
 * uses, and plug in through the internal {@code Style} SPI.
 */
package dev.blackmarlin.express;
