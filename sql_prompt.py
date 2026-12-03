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
ACCESS_FIXTURES = """
    CREATE TABLE app_users (user_id INTEGER PRIMARY KEY, username TEXT, account_status TEXT);
    CREATE TABLE user_roles (user_id INTEGER, role_code TEXT);
    CREATE TABLE support_cases (case_id INTEGER PRIMARY KEY, summary TEXT, priority TEXT, status TEXT, assignee_id INTEGER);
    INSERT INTO app_users VALUES (1, 'training_customer', 'ACTIVE'), (2, 'training_support', 'ACTIVE');
    INSERT INTO user_roles VALUES (1, 'CUSTOMER'), (2, 'SUPPORT');
"""
SUPPORT_CASES = {
    "ibs": (71, "Transfer returned HTTP 503", "P2", "OPEN", 2),
    "eimp": (32, "Claim submission timed out", "P2", "OPEN", 2),
}
SCHEMA_TABLES = {
    "ibs": {"business": {"accounts", "transfers"}},
    "eimp": {"business": {"policies", "claims"}},
}
SHARED_SCHEMA_TABLES = {
    "user": {"app_users", "user_roles"},
    "support": {"support_cases"},
}


def authorize(tables, action, object_name, detail, database, source):
    if action == sqlite3.SQLITE_SELECT:
        return sqlite3.SQLITE_OK
    if action == sqlite3.SQLITE_READ and database in {"main", None}:
        if object_name in tables:
            return sqlite3.SQLITE_OK
    if action == sqlite3.SQLITE_FUNCTION and detail in FUNCTIONS:
        return sqlite3.SQLITE_OK
    return sqlite3.SQLITE_DENY


def run_sql(payload):
    app = payload.get("app")
    sql = payload.get("command")
    if not isinstance(app, str) or app not in FIXTURES or not isinstance(sql, str) or not 0 < len(sql.strip()) <= 2000:
        raise ValueError("Choose IBS or EIMP and enter a SQL query of up to 2,000 characters.")
    schema = payload.get("schema", "business")
    if not isinstance(schema, str) or schema not in {"business", *SHARED_SCHEMA_TABLES}:
        raise ValueError("Choose Business, User Access, or Support.")
    tables = SCHEMA_TABLES[app].get(schema) or SHARED_SCHEMA_TABLES[schema]
    with closing(sqlite3.connect(":memory:")) as db:
        db.executescript(FIXTURES[app])
        db.executescript(ACCESS_FIXTURES)
        db.execute("INSERT INTO support_cases VALUES (?, ?, ?, ?, ?)", SUPPORT_CASES[app])
        db.execute("PRAGMA query_only = ON")
        db.set_authorizer(lambda *args: authorize(tables, *args))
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
                raise ValueError("Only read-only SELECT queries on tables in the selected schema are allowed.") from error
            raise ValueError(str(error)) from error
    return {
        "columns": columns,
        "rows": [[None if value is None else str(value) for value in row] for row in rows[:50]],
        "truncated": len(rows) > 50,
        "exit": 0,
    }
