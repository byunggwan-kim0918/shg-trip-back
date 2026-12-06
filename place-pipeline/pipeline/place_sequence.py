"""Check the place ID allocator after restoring a snapshot with explicit IDs."""
import argparse
import json
import os

import psycopg
from psycopg import sql

from .core_rebuild import configure_transaction


def check(conn, apply):
    with conn.transaction():
        if not apply:
            conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
        database = configure_transaction(conn, apply)
        if apply:
            conn.execute("LOCK TABLE places IN SHARE ROW EXCLUSIVE MODE")
        allocator = conn.execute("""
            SELECT n.nspname,c.relname,s.seqincrement,s.seqmax,s.seqcycle
            FROM pg_sequence s JOIN pg_class c ON c.oid=s.seqrelid JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE c.oid=pg_get_serial_sequence('public.places','id')::regclass
        """).fetchone()
        if allocator is None:
            raise ValueError("places.id does not have an owned sequence")
        schema, sequence, increment, maximum, cycle = allocator
        if increment != 1 or cycle:
            raise ValueError("places.id requires an ascending non-cycling allocator")
        relation = sql.Identifier(schema, sequence)
        last, called = conn.execute(sql.SQL("SELECT last_value,is_called FROM {}").format(relation)).fetchone()
        current = last + int(called)
        largest = conn.execute("SELECT coalesce(max(id),0) FROM public.places").fetchone()[0]
        if max(current, largest + 1) > maximum:
            raise ValueError("place ID allocator is exhausted")
        restart = current <= largest
        if apply and restart:
            conn.execute(sql.SQL("ALTER SEQUENCE {} RESTART WITH {}").format(relation, sql.Literal(largest + 1)))
        return {"database": database, "largest_place_id": largest, "next_before": current,
                "next_after": largest + 1 if apply and restart else current, "needs_alignment": restart,
                "aligned": apply and restart}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply-isolated", action="store_true")
    args = parser.parse_args()
    with psycopg.connect(os.environ["PLACE_CORE_DSN"], autocommit=True) as conn:
        result = check(conn, args.apply_isolated)
    print(json.dumps(result))
    return int(result["needs_alignment"] and not args.apply_isolated)


if __name__ == "__main__":
    raise SystemExit(main())
