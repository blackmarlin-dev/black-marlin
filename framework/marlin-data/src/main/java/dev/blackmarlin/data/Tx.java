package dev.blackmarlin.data;

import java.util.List;
import java.util.Optional;

/** Queries that run in one transaction. Get one from {@link Db#inTransaction}. */
public interface Tx {

    <T> List<T> query(String sql, RowMapper<T> mapper, Object... params);

    <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... params);

    int update(String sql, Object... params);
}
