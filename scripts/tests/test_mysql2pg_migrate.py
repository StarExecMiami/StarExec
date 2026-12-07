#!/usr/bin/env python3
"""In-memory unit tests for PostgreSQL session configuration in scripts/mysql2pg/migrate.py."""

import os
import sys
import types
import unittest
from unittest import mock

from scripts.mysql2pg import migrate


class _FakeCursor:
    def __init__(self, conn: "_FakeConnection") -> None:
        self._conn = conn

    def __enter__(self) -> "_FakeCursor":
        return self

    def __exit__(self, exc_type, exc, tb) -> bool:
        return False

    def execute(self, sql: str) -> None:
        self._conn.record_execute(sql)


class _FakeConnection:
    """Minimal in-memory PostgreSQL connection modeling autocommit and SET SESSION semantics."""

    def __init__(self, autocommit: bool = False) -> None:
        self.autocommit = autocommit
        self.executed: list[tuple[str, bool]] = []
        self.commit_count = 0
        self.rollback_count = 0
        self.committed_settings: dict[str, str] = {}
        self.tx_settings: dict[str, str] = {}
        self.vacuum_snapshots: list[tuple[str, bool, dict[str, str]]] = []

    def cursor(self) -> _FakeCursor:
        return _FakeCursor(self)

    def commit(self) -> None:
        self.commit_count += 1
        self.committed_settings.update(self.tx_settings)
        self.tx_settings.clear()

    def rollback(self) -> None:
        self.rollback_count += 1
        self.tx_settings.clear()

    def active_settings(self) -> dict[str, str]:
        merged = dict(self.committed_settings)
        merged.update(self.tx_settings)
        return merged

    def record_execute(self, sql: str) -> None:
        self.executed.append((sql, self.autocommit))
        if sql.startswith("SET SESSION ") and "=" in sql:
            lhs, rhs = sql[len("SET SESSION ") :].split("=", 1)
            key = lhs.strip()
            val = rhs.strip()
            if self.autocommit:
                self.committed_settings[key] = val
            else:
                self.tx_settings[key] = val
        elif sql.startswith("VACUUM "):
            if not self.autocommit:
                raise RuntimeError("VACUUM cannot run inside a transaction block")
            self.vacuum_snapshots.append((sql, self.autocommit, self.active_settings()))


class MigratePostgresSessionTests(unittest.TestCase):
    def test_connect_postgres_disables_parallel_workers(self):
        fake_conn = _FakeConnection(autocommit=False)
        fake_psycopg2 = types.ModuleType("psycopg2")
        fake_psycopg2.connect = mock.Mock(return_value=fake_conn)

        with mock.patch.dict(sys.modules, {"psycopg2": fake_psycopg2}):
            with mock.patch.dict(os.environ, {"PGHOST": "localhost", "PGDATABASE": "testdb"}, clear=False):
                os.environ.pop("DATABASE_URL", None)
                conn = migrate.connect_postgres()

        self.assertIs(conn, fake_conn)
        self.assertFalse(conn.autocommit)
        self.assertEqual(
            conn.executed,
            [
                ("SET SESSION synchronous_commit = off", True),
                ("SET SESSION max_parallel_maintenance_workers = 0", True),
                ("SET SESSION max_parallel_workers_per_gather = 0", True),
            ],
        )
        conn.rollback()
        self.assertEqual(conn.active_settings()["synchronous_commit"], "off")
        self.assertEqual(conn.active_settings()["max_parallel_maintenance_workers"], "0")
        self.assertEqual(conn.active_settings()["max_parallel_workers_per_gather"], "0")

    def test_clear_target_tables_runs_vacuum_with_parallel_workers_disabled(self):
        fake_conn = _FakeConnection(autocommit=False)
        fake_psycopg2 = types.ModuleType("psycopg2")
        fake_psycopg2.connect = mock.Mock(return_value=fake_conn)

        with mock.patch.dict(sys.modules, {"psycopg2": fake_psycopg2}):
            with mock.patch.dict(os.environ, {"PGHOST": "localhost", "PGDATABASE": "testdb"}, clear=False):
                os.environ.pop("DATABASE_URL", None)
                conn = migrate.connect_postgres()

        migrate.clear_target_tables(conn, "starexec", [{"name": "users"}, {"name": "jobs"}])

        self.assertFalse(conn.autocommit)
        sql_order = [sql for sql, _ in conn.executed]
        idx_maint = sql_order.index("SET SESSION max_parallel_maintenance_workers = 0")
        idx_gather = sql_order.index("SET SESSION max_parallel_workers_per_gather = 0")
        idx_del_jobs = sql_order.index('DELETE FROM "starexec"."jobs"')
        idx_vac_jobs = sql_order.index('VACUUM "starexec"."jobs"')
        idx_vac_users = sql_order.index('VACUUM "starexec"."users"')

        self.assertLess(idx_maint, idx_del_jobs)
        self.assertLess(idx_gather, idx_del_jobs)
        self.assertLess(idx_del_jobs, idx_vac_jobs)
        self.assertLess(idx_vac_jobs, idx_vac_users)

        self.assertEqual(len(conn.vacuum_snapshots), 2)
        for sql, ac, settings in conn.vacuum_snapshots:
            self.assertTrue(ac, msg=f"{sql} ran without autocommit")
            self.assertEqual(settings.get("max_parallel_maintenance_workers"), "0")
            self.assertEqual(settings.get("max_parallel_workers_per_gather"), "0")

    def test_configure_pg_session_handles_autocommit_false_and_true(self):
        conn_tx = _FakeConnection(autocommit=False)
        migrate.configure_pg_session(conn_tx)
        self.assertEqual(conn_tx.commit_count, 1)
        self.assertFalse(conn_tx.autocommit)
        conn_tx.rollback()
        self.assertEqual(conn_tx.active_settings()["max_parallel_maintenance_workers"], "0")
        self.assertEqual(conn_tx.active_settings()["max_parallel_workers_per_gather"], "0")

        conn_ac = _FakeConnection(autocommit=True)
        migrate.configure_pg_session(conn_ac)
        self.assertEqual(conn_ac.commit_count, 0)
        self.assertTrue(conn_ac.autocommit)
        self.assertEqual(conn_ac.active_settings()["max_parallel_maintenance_workers"], "0")
        self.assertEqual(conn_ac.active_settings()["max_parallel_workers_per_gather"], "0")


if __name__ == "__main__":
    unittest.main()
