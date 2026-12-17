"""Журнал на существующей SQLite-базе после добавления индексов."""
from contextlib import closing

from sonar.admin.users import audit_page
from sonar.db import connect


def test_audit_indexes_migrate_existing_db_without_changing_pages(tmp_path):
    path = tmp_path / "audit.db"
    with closing(connect(path)) as con:
        con.execute("DROP INDEX admin_audit_recent")
        con.execute("DROP INDEX admin_audit_action_recent")
        con.executemany(
            "INSERT INTO admin_audit(id, at, admin, action, detail) VALUES (?, ?, ?, ?, ?)",
            [(i, 1_000 + i // 7, "synthetic", "ban" if i % 2 else "login", '{"detail":"example"}')
             for i in range(1, 251)],
        )
        expected = {(action, page): audit_page(con, action, page)
                    for action in (None, "ban", "missing") for page in (1, 2, 3)}

    with closing(connect(path)) as con:
        for index, columns in (
            ("admin_audit_recent", [("at", 1), ("id", 1)]),
            ("admin_audit_action_recent", [("action", 0), ("at", 1), ("id", 1)]),
        ):
            assert [(r["name"], r["desc"]) for r in con.execute(f"PRAGMA index_xinfo({index})") if r["key"]] == columns

        # Включая совпадающие времена, следующую страницу, пустой фильтр, детали и точный счетчик.
        assert {(action, page): audit_page(con, action, page) for action, page in expected} == expected
        rows, total = audit_page(con, "ban", 2)
        assert total == 125 and [r["id"] for r in rows] == list(range(49, 0, -2))
        assert rows[0]["detail"] == '{"detail":"example"}' and rows[0]["user_login"] is None
