import time
from psycopg import sql

REFERENCES=(
    ('itinerary_steps','place_id'),
    ('alternative_options','place_id'),
    ('itineraries','cover_place_id'),
    ('user_place_wishlists','place_id'),
)
COUNTRIES=('KR','JP','CN','TW','VN')

def ref_query(table,column,probe=False):
    take=sql.SQL(" ORDER BY id LIMIT 128") if probe else sql.SQL("")
    return sql.SQL("""
        WITH refs AS MATERIALIZED (
            SELECT id, {col} AS place_id FROM {tbl} WHERE {col} IS NOT NULL {take}
        ), distinct_ids AS MATERIALIZED (SELECT DISTINCT place_id FROM refs),
        exact_ids AS MATERIALIZED (
            SELECT a.place_id, lookup.id IS NOT NULL AS exists_here
            FROM distinct_ids a
            LEFT JOIN LATERAL (SELECT p.id FROM places p WHERE p.id=a.place_id LIMIT 1) lookup ON true
        )
        SELECT count(*), count(*) FILTER (WHERE NOT exists_here),
               md5(string_agg(r.id::text||':'||r.place_id::text,',' ORDER BY r.id)),
               md5(string_agg(r.id::text||':'||r.place_id::text,',' ORDER BY r.id)
                       FILTER (WHERE NOT exists_here))
        FROM refs r JOIN exact_ids USING (place_id)
    """).format(tbl=sql.Identifier('public',table),col=sql.Identifier(column),take=take)

def plan_nodes(node):
    yield node
    for child in node.get('Plans',[]):
        yield from plan_nodes(child)

def table_read_plan(conn, table, col):
    rows=conn.execute(sql.SQL("EXPLAIN (FORMAT JSON) ")+ref_query(table,col)).fetchone()[0]
    nodes=[n for n in plan_nodes(rows[0]['Plan']) if n.get('Relation Name')=='places']
    names={n.get('Index Name') for n in nodes if 'Index' in n['Node Type'] and n.get('Index Name')}
    if any(n['Node Type']=='Seq Scan' for n in nodes) or not names:
        raise RuntimeError('places_reference_index_required')
    return sorted(names)

def cold_probe(conn):
    query=sql.SQL("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) ")+ref_query('itinerary_steps','place_id',probe=True)
    out=[]
    for _ in range(2):
        plan=conn.execute(query).fetchone()[0][0]
        root=plan['Plan']
        out.append(dict(milliseconds=plan['Execution Time'],read_blocks=root.get('Shared Read Blocks',0),
                        hit_blocks=root.get('Shared Hit Blocks',0)))
    return out

def refs(conn,inspect=False):
    result={}; plans={}; timings={}
    for table,key in REFERENCES:
        exists=conn.execute("SELECT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name=%s AND column_name=%s)",(table,key)).fetchone()[0]
        if not exists: continue
        if inspect: plans[table]=table_read_plan(conn,table,key)
        now=time.monotonic()
        result[table]=conn.execute(ref_query(table,key)).fetchone()
        timings[table]=round((time.monotonic()-now)*1000,1)
    return result,plans,timings

def inventory(conn):
    query="""SELECT count(*),count(enriched_at),count(*) FILTER(WHERE enriched_at IS NOT NULL AND enrich_input_fp <> ''),
              count(*) FILTER(WHERE embedding IS NOT NULL),
              count(*) FILTER(WHERE embedding IS NOT NULL AND embedding_text_fp <> '')
            FROM places WHERE country=%s"""
    plans={}
    out={}
    for country in COUNTRIES:
        plan=conn.execute("EXPLAIN (FORMAT JSON) "+query,(country,)).fetchone()[0][0]['Plan']
        paths=sorted(set(n['Node Type'] for n in plan_nodes(plan) if n.get('Relation Name')=='places'))
        indexes=sorted(set(n['Index Name'] for n in plan_nodes(plan) if n.get('Index Name')))
        start=time.monotonic()
        out[country]=conn.execute(query,(country,)).fetchone()
        plans[country]={'paths':paths,'indexes':indexes,'milliseconds':round((time.monotonic()-start)*1000,1)}
    typ=conn.execute("SELECT format_type(atttypid,atttypmod) FROM pg_attribute WHERE attrelid='places'::regclass AND attname='embedding'").fetchone()[0]
    return out,typ,plans
