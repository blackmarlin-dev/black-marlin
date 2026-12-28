-- The schema as JSON, for db/schema.json. Run by `marlin db sync` on a database that has every
-- migration applied. Types are format_type names with their sizes ("integer", "text[]",
-- "character varying(80)", "numeric(19,4)"), with domains resolved to their base type, and each
-- column has its comment (null for none); ordering is stable so the file diffs well.
-- "indexes" holds every index but the primary key: key columns (or expressions), their order,
-- uniqueness, method and partial-index predicate, for @Index and @Unique.
select json_build_object(
  'postgres', current_setting('server_version'),
  'enums', coalesce((
    select json_object_agg(n.nspname || '.' || t.typname,
      (select json_agg(e.enumlabel order by e.enumsortorder) from pg_enum e where e.enumtypid = t.oid)
      order by n.nspname, t.typname)
    from pg_type t join pg_namespace n on n.oid = t.typnamespace
    where t.typtype = 'e'), '{}'::json),
  'tables', coalesce((
    select json_agg(tb order by tb->>'schema', tb->>'name') from (
      select json_build_object(
        'schema', n.nspname,
        'name', c.relname,
        'columns', (
          select json_agg(json_build_object(
              'name', a.attname,
              'type', format_type(case when t.typtype = 'd' then t.typbasetype else a.atttypid end,
                                  case when t.typtype = 'd' then t.typtypmod else a.atttypmod end),
              'enum', t.typtype = 'e',
              'nullable', not a.attnotnull,
              'default', pg_get_expr(d.adbin, d.adrelid),
              'identity', a.attidentity <> '',
              'generated', a.attgenerated <> '',
              'comment', col_description(a.attrelid, a.attnum))
            order by a.attnum)
          from pg_attribute a
          join pg_type t on t.oid = a.atttypid
          left join pg_attrdef d on d.adrelid = a.attrelid and d.adnum = a.attnum
          where a.attrelid = c.oid and a.attnum > 0 and not a.attisdropped),
        'primaryKey', coalesce((
          select json_agg(a.attname order by k.ord)
          from pg_index i
          cross join unnest(i.indkey::int2[]) with ordinality k(attnum, ord)
          join pg_attribute a on a.attrelid = i.indrelid and a.attnum = k.attnum
          where i.indrelid = c.oid and i.indisprimary), '[]'::json),
        'unique', coalesce((
          select json_agg(u.columns order by u.name) from (
            select ic.relname as name, (
                select json_agg(a.attname order by k.ord)
                from unnest(i.indkey::int2[]) with ordinality k(attnum, ord)
                join pg_attribute a on a.attrelid = i.indrelid and a.attnum = k.attnum) as columns
            from pg_index i join pg_class ic on ic.oid = i.indexrelid
            where i.indrelid = c.oid and i.indisunique and not i.indisprimary
              and i.indpred is null and 0 <> all(i.indkey::int2[])) u), '[]'::json),
        'indexes', coalesce((
          select json_agg(json_build_object(
              'name', ic.relname,
              'columns', (select json_agg(pg_get_indexdef(i.indexrelid, k.ord, true) order by k.ord)
                          from generate_series(1, i.indnkeyatts::int) k(ord)),
              'descending', (select json_agg((i.indoption[k.ord - 1] & 1) = 1 order by k.ord)
                             from generate_series(1, i.indnkeyatts::int) k(ord)),
              'unique', i.indisunique,
              'method', am.amname,
              'where', pg_get_expr(i.indpred, i.indrelid, true))
            order by ic.relname)
          from pg_index i
          join pg_class ic on ic.oid = i.indexrelid
          join pg_am am on am.oid = ic.relam
          where i.indrelid = c.oid and not i.indisprimary), '[]'::json),
        'foreignKeys', coalesce((
          select json_agg(json_build_object(
              'name', co.conname,
              'columns', (select json_agg(a.attname order by k.ord)
                          from unnest(co.conkey) with ordinality k(attnum, ord)
                          join pg_attribute a on a.attrelid = co.conrelid and a.attnum = k.attnum),
              'table', fn.nspname || '.' || fc.relname,
              'references', (select json_agg(a.attname order by k.ord)
                             from unnest(co.confkey) with ordinality k(attnum, ord)
                             join pg_attribute a on a.attrelid = co.confrelid and a.attnum = k.attnum))
            order by co.conname)
          from pg_constraint co
          join pg_class fc on fc.oid = co.confrelid
          join pg_namespace fn on fn.oid = fc.relnamespace
          where co.conrelid = c.oid and co.contype = 'f'), '[]'::json)
      ) as tb
      from pg_class c join pg_namespace n on n.oid = c.relnamespace
      where c.relkind in ('r', 'p') and not c.relispartition
        and n.nspname not in ('pg_catalog', 'information_schema') and n.nspname not like 'pg\_toast%'
    ) s), '[]'::json)
)::text;
