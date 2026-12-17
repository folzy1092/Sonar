"""Локальный импорт лайков из старого ZIP или восстановленной SQLite."""
from __future__ import annotations

import argparse
import json
import sqlite3
import tempfile
from contextlib import closing
from pathlib import Path

from .bot.restore import SQLITE_MAGIC, RestoreError, apply, extract_db, preview
from .db import tx


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("copy", type=Path)
    parser.add_argument("--target", required=True, type=Path)
    parser.add_argument("--user", required=True)
    parser.add_argument("--apply", action="store_true", help="Записать недостающие лайки")
    args = parser.parse_args(argv)
    copy = args.copy.resolve()
    target = args.target.resolve()
    if not copy.is_file() or not target.is_file() or copy.samefile(target):
        parser.error("Нужны два разных существующих файла: копия и целевая база.")
    try:
        with tempfile.TemporaryDirectory(prefix="sonar-likes-") as directory:
            with copy.open("rb") as source:
                plain_sqlite = source.read(len(SQLITE_MAGIC)) == SQLITE_MAGIC
            snapshot = copy if plain_sqlite else extract_db(copy, Path(directory))
            mode = "rw" if args.apply else "ro"
            with closing(sqlite3.connect(f"{target.as_uri()}?mode={mode}", uri=True, isolation_level=None)) as con:
                con.row_factory = sqlite3.Row
                if args.apply:
                    con.execute("PRAGMA foreign_keys = ON")
                    with tx(con):
                        result = preview(con, args.user, snapshot)
                        if isinstance(result, str):
                            raise RestoreError(result)
                        outcome = apply(con, result["user_id"], snapshot)
                    print(json.dumps({"applied": True, **outcome}, ensure_ascii=False))
                else:
                    result = preview(con, args.user, snapshot)
                    if isinstance(result, str):
                        raise RestoreError(result)
                    print(json.dumps({"applied": False, **result}, ensure_ascii=False))
    except (RestoreError, sqlite3.Error, OSError) as exc:
        parser.exit(1, f"Восстановление не выполнено: {exc}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
