"""Read-only SQLite exercises using fictional application data."""
from contextlib import closing
import sqlite3

FIXTURES = {
    "ibs": """
        CREATE TABLE accounts (account_id INTEGER PRIMARY KEY, customer TEXT, balance_inr INTEGER);
        CREATE TABLE transfers (transfer_id INTEGER PRIMARY KEY, account_id INTEGER, amount_inr INTEGER, status TEXT);
        INSERT INTO accounts VALUES (101, 'Training Customer A', 9000), (102, 'Training Customer B', 6000);
        INSERT INTO transfers VALUES (1001, 101, 1000, 'POSTED'), (1002, 102, 500, 'FAILED');
    """,
    "eimp": """
        CREATE TABLE policies (policy_id INTEGER PRIMARY KEY, product TEXT, status TEXT);
        CREATE TABLE claims (claim_id INTEGER PRIMARY KEY, policy_id INTEGER, amount_inr INTEGER, status TEXT);
        INSERT INTO policies VALUES (201, 'Health', 'ACTIVE'), (202, 'Motor', 'PENDING');
        INSERT INTO claims VALUES (2001, 201, 150, 'SUBMITTED'), (2002, 201, 500, 'APPROVED');
    """,
}
FUNCTIONS = {
    "abs", "avg", "coalesce", "count", "date", "ifnull", "length",
    "lower", "max", "min", "nullif", "round", "substr", "sum", "trim", "upper",
}


def authorize(action, object_name, detail, database, source):
    if action == sqlite3.SQLITE_SELECT:
        return sqlite3.SQLITE_OK
    if action == sqlite3.SQLITE_READ and database in {"main", None}:
        if object_name in {"accounts", "transfers", "policies", "claims"}:
            return sqlite3.SQLITE_OK
    if action == sqlite3.SQLITE_FUNCTION and detail in FUNCTIONS:
        return sqlite3.SQLITE_OK
    return sqlite3.SQLITE_DENY


def run_sql(payload):
    app = payload.get("app")
    sql = payload.get("command")
    if not isinstance(app, str) or app not in FIXTURES or not isinstance(sql, str) or not 0 < len(sql.strip()) <= 2000:
        raise ValueError("Choose IBS or EIMP and enter a SQL query of up to 2,000 characters.")
    with closing(sqlite3.connect(":memory:")) as db:
        db.executescript(FIXTURES[app])
        db.execute("PRAGMA query_only = ON")
        db.set_authorizer(authorize)
        db.setlimit(sqlite3.SQLITE_LIMIT_LENGTH, 8192)
        remaining = iter(range(1000))
        db.set_progress_handler(lambda: next(remaining, None) is None, 100)
        try:
            cursor = db.execute(sql)
            if not cursor.description:
                raise ValueError("Enter one SELECT query.")
            columns = [column[0] for column in cursor.description]
            rows = cursor.fetchmany(51)
        except sqlite3.Error as error:
            if "authorized" in str(error) or "prohibited" in str(error):
                raise ValueError("Only read-only SELECT queries on the training tables are allowed.") from error
            raise ValueError(str(error)) from error
    def format_row(values):
        return " | ".join("NULL" if value is None else str(value)[:120] for value in values)
    lines = [format_row(columns), *(format_row(row) for row in rows[:50])]
    lines.append("Showing first 50 rows." if len(rows) > 50 else f"{len(rows)} row(s).")
    return {"stdout": "\n".join(lines)[:16000], "stderr": "", "exit": 0}
