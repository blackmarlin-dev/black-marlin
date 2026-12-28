package dev.blackmarlin.data;

import java.util.function.Consumer;

/**
 * Conditions in brackets, as TypeORM writes them:
 *
 * <pre>{@code
 * users.createQueryBuilder("user")
 *     .where("user.registered = :registered", Map.of("registered", true))
 *     .andWhere(new Brackets(qb -> qb
 *         .where("user.firstName = :first", Map.of("first", "Timber"))
 *         .orWhere("user.lastName = :last", Map.of("last", "Saw"))))
 *     .getMany();
 * }</pre>
 */
public final class Brackets {

    private final Consumer<WhereExpressionBuilder> conditions;

    public Brackets(Consumer<WhereExpressionBuilder> conditions) {
        this.conditions = conditions;
    }

    Consumer<WhereExpressionBuilder> conditions() {
        return conditions;
    }
}
