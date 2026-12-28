package dev.blackmarlin.data;

import java.util.Map;

/**
 * The {@code where} methods of a {@link QueryBuilder}, as TypeORM names them; a {@link Brackets}
 * callback gets one to group conditions in brackets.
 */
public interface WhereExpressionBuilder {

    /** Sets the condition, replacing earlier ones: {@code where("user.name = :name", Map.of("name", name))}. */
    WhereExpressionBuilder where(String condition, Map<String, ?> parameters);

    WhereExpressionBuilder where(String condition);

    /** Sets a bracketed group of conditions, replacing earlier ones. */
    WhereExpressionBuilder where(Brackets brackets);

    /** Adds a condition that must also hold. */
    WhereExpressionBuilder andWhere(String condition, Map<String, ?> parameters);

    WhereExpressionBuilder andWhere(String condition);

    WhereExpressionBuilder andWhere(Brackets brackets);

    /** Adds a condition that may hold instead. */
    WhereExpressionBuilder orWhere(String condition, Map<String, ?> parameters);

    WhereExpressionBuilder orWhere(String condition);

    WhereExpressionBuilder orWhere(Brackets brackets);
}
