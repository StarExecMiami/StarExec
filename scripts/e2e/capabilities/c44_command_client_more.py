"""44: StarexecCommand calls that did not match the server (beyond benchmark upload, see 41).

Runs the client named by E2E_COMMAND_CLASSES / E2E_COMMAND_CLASSPATH (see capability 41) in one
session, and checks each result against what the server recorded:

- 44.1 getjobpairs: the query named the ids as id[], unencoded, which Tomcat refuses (HTTP 400).
- 44.2 pushspacexml: the server answers an accepted upload with a redirect to its status page and
  no New_ID cookie, which the client read as an internal error.
- 44.3 setspacepublic: the server answers HTTP 200 with success=false when it refuses, which the
  client read as success.
- 44.4 pushsolver set=: the client parsed the parameter's name instead of its value, and sent the
  profile as "setting" where the server reads "settingId".

44.5-44.9 cover what only the legacy StarexecCommandTests sequence exercised, which runs nowhere in
CI: a wrong password is refused, lsbenchmarks/lssolvers list exactly the space's rows, viewsolver
prints the stored name, getspace/getspacehierarchy write readable zips, and setfirstname changes
the stored name (restored afterwards).
"""

import os
import re
import subprocess
import tempfile
import zipfile

from lib.report import Blocked

from capabilities.c41_command_client import LOGBACK_STATUS, PROMPT, _command, _session


def run_command_client_more(cap, ctx):
    uid, personal = ctx.state.need("owner_user", "owner_personal_space")
    pairs = ctx.db.scalar(
        "SELECT string_agg(id::text, ',' ORDER BY id) FROM (SELECT p.id FROM starexec.job_pairs p "
        f"JOIN starexec.jobs j ON j.id = p.job_id WHERE j.user_id = {int(uid)} AND p.status_code = 7 "
        "AND p.job_id = (SELECT p2.job_id FROM starexec.job_pairs p2 JOIN starexec.jobs j2 ON "
        f"j2.id = p2.job_id WHERE j2.user_id = {int(uid)} AND p2.status_code = 7 GROUP BY p2.job_id "
        "HAVING count(*) >= 2 ORDER BY p2.job_id DESC LIMIT 1) ORDER BY p.id LIMIT 2) x;",
        record=False,
    )
    xml_source = ctx.db.scalar(
        "SELECT max(c.child_id) FROM starexec.set_assoc c JOIN starexec.spaces s ON s.id = c.child_id "
        f"JOIN starexec.user_assoc u ON u.space_id = s.id AND u.user_id = {int(uid)} "
        "JOIN starexec.permissions p ON p.id = u.permission AND p.is_leader;",
        record=False,
    )
    foreign = ctx.db.scalar(
        "SELECT min(s.id) FROM starexec.spaces s WHERE NOT s.public_access AND s.id > 1 AND NOT EXISTS ("
        "SELECT 1 FROM starexec.user_assoc u JOIN starexec.permissions p ON p.id = u.permission "
        f"WHERE u.space_id = s.id AND u.user_id = {int(uid)} AND p.is_leader);",
        record=False,
    )
    profile = ctx.db.scalar(
        "SELECT min(id) FROM starexec.default_settings;", record=False
    )
    solver_fx = ctx.fx.get("files", {}).get("fixture-solver.zip")
    if not (pairs and xml_source and foreign and profile and solver_fx):
        raise Blocked(
            f"missing inputs: pairs={pairs} xml_source={xml_source} foreign={foreign} "
            f"profile={profile} solver={bool(solver_fx)}"
        )

    work = tempfile.mkdtemp(prefix="c44-")
    pairs_zip = os.path.join(work, "pairs.zip")
    space_zip = os.path.join(work, "space.zip")
    solvers_before = ctx.db.int(
        f"SELECT count(*) FROM starexec.solver_assoc WHERE space_id = {int(personal)};"
    )
    xml_jobs_before = ctx.db.int("SELECT count(*) FROM starexec.space_xml_uploads;")
    chunks, _ = _session(
        ctx,
        uid,
        [
            f"getjobpairs id={pairs} out={pairs_zip}",
            f"getspacexml id={int(xml_source)} out={space_zip}",
            f"pushspacexml f={space_zip} id={int(personal)}",
            f"setspacepublic id={int(foreign)} hier=",
            f"pushsolver f={solver_fx['path']} id={int(personal)} n=c44-solver set={int(profile)}",
        ],
    )

    def out(i):
        return chunks[2 + i] if len(chunks) > 2 + i else ""

    entries = []
    if os.path.isfile(pairs_zip):
        try:
            with zipfile.ZipFile(pairs_zip) as z:
                entries = z.namelist()
        except zipfile.BadZipFile:
            entries = ["<not a zip>"]
    cap.check(
        "1",
        "getjobpairs downloads the output of the listed pairs",
        "getjobpairs with two pair ids of one finished job prints no error and writes a zip of their"
        " output",
        {"client_output": "no ERROR", "zip_entries": ">= 2"},
        {"pairs": pairs, "client_output": out(0)[:300], "zip_entries": len(entries)},
        "ERROR" not in out(0) and len(entries) >= 2,
        [],
    )

    xml_jobs_after = ctx.db.int("SELECT count(*) FROM starexec.space_xml_uploads;")
    cap.check(
        "2",
        "pushspacexml reports an upload the server accepted",
        "getspacexml writes the space's XML; pushspacexml of it prints no error, and the server"
        " records one new space XML upload",
        {"getspacexml": "no ERROR", "pushspacexml": "no ERROR", "new_xml_uploads": 1},
        {
            "source_space": xml_source,
            "getspacexml_output": out(1)[:200],
            "space_zip_written": os.path.isfile(space_zip),
            "pushspacexml_output": out(2)[:300],
            "new_xml_uploads": xml_jobs_after - xml_jobs_before,
        },
        "ERROR" not in out(1)
        and os.path.isfile(space_zip)
        and "ERROR" not in out(2)
        and xml_jobs_after - xml_jobs_before == 1,
        [],
    )

    still_private = ctx.db.scalar(
        f"SELECT NOT public_access FROM starexec.spaces WHERE id = {int(foreign)};",
        record=False,
    )
    cap.check(
        "3",
        "setspacepublic reports a refusal as an error",
        "setspacepublic on a space the user does not lead prints an error, and the space stays private",
        {"client_output": "ERROR ...", "still_private": "t"},
        {
            "space": foreign,
            "client_output": out(3)[:300],
            "still_private": still_private,
        },
        "ERROR" in out(3) and still_private == "t",
        [],
    )

    solvers_after = ctx.db.int(
        f"SELECT count(*) FROM starexec.solver_assoc WHERE space_id = {int(personal)};"
    )
    cap.check(
        "4",
        "pushsolver with a settings profile uploads the solver",
        "pushsolver with set=<profile id> prints no error and the solver appears in the space",
        {"client_output": "no ERROR", "new_solvers": 1},
        {
            "profile": profile,
            "client_output": out(4)[:300],
            "new_solvers": solvers_after - solvers_before,
        },
        "ERROR" not in out(4) and solvers_after - solvers_before == 1,
        [],
    )

    _listings_downloads_and_settings(cap, ctx, uid, personal, work)


def _zip_names(path):
    if not os.path.isfile(path):
        return None
    try:
        with zipfile.ZipFile(path) as z:
            return z.namelist()
    except zipfile.BadZipFile:
        return None


def _listed_ids(chunk):
    return {int(m) for m in re.findall(r"^id=(\d+) : name=", chunk, re.M)}


def _bad_login(ctx, uid):
    """The client with a wrong password: it must say so, and refuse the next command."""
    email = ctx.db.scalar(f"SELECT email FROM starexec.users WHERE id={int(uid)};", record=False)
    lines = [f"login u={email} p=not-the-password-c44 addr={ctx.cfg.base_url}/", "lssubspaces id=1", "exit"]
    r = subprocess.run(_command(ctx), input="\n".join(lines) + "\n", capture_output=True, text=True, timeout=120)
    chunks = [
        "\n".join(line for line in c.splitlines() if not LOGBACK_STATUS.match(line)).strip()
        for c in r.stdout.split(PROMPT)
    ]
    return chunks


def _listings_downloads_and_settings(cap, ctx, uid, personal, work):
    """Commands only the legacy StarexecCommandTests sequence exercised (44.5-44.9)."""
    bench_space = ctx.db.scalar(
        "SELECT max(b.space_id) FROM starexec.bench_assoc b JOIN starexec.user_assoc u ON u.space_id = b.space_id "
        f"AND u.user_id = {int(uid)} JOIN starexec.permissions p ON p.id = u.permission AND p.is_leader;",
        record=False,
    )
    solver_id = ctx.db.scalar(
        f"SELECT max(solver_id) FROM starexec.solver_assoc WHERE space_id = {int(personal)};", record=False
    )
    first_name = ctx.db.scalar(f"SELECT first_name FROM starexec.users WHERE id={int(uid)};", record=False)

    chunks = _bad_login(ctx, uid)
    login, after = (chunks[1] if len(chunks) > 1 else ""), (chunks[2] if len(chunks) > 2 else "")
    cap.check(
        "5",
        "a wrong password is refused by the client",
        "login with a wrong password prints an error, and the next command is not answered with a listing",
        {"login_output": "ERROR ...", "next_command": "no id= lines"},
        {"login_output": login[:300], "next_command": after[:300]},
        "ERROR" in login and not _listed_ids(after),
        ["login"],
    )

    if not (bench_space and solver_id and first_name is not None):
        cap.blocked(
            "6",
            "listing, view, space download and user settings",
            f"needs a led space with benchmarks ({bench_space}), a solver in the personal space ({solver_id})"
            f" and the user's first name ({first_name is not None})",
        )
        return

    space_zip = os.path.join(work, "space-only.zip")
    tree_zip = os.path.join(work, "space-tree.zip")
    new_name = "Cfourfirst"
    chunks, _ = _session(
        ctx,
        uid,
        [
            f"lsbenchmarks id={int(bench_space)}",
            f"lssolvers id={int(personal)}",
            f"viewsolver id={int(solver_id)}",
            f"getspace id={int(bench_space)} out={space_zip}",
            f"getspacehierarchy id={int(bench_space)} out={tree_zip}",
            f"setfirstname val={new_name}",
        ],
    )

    def out(i):
        return chunks[2 + i] if len(chunks) > 2 + i else ""

    want_benches = {
        int(x)
        for x in (
            ctx.db.scalar(
                f"SELECT string_agg(bench_id::text, ',') FROM starexec.bench_assoc WHERE space_id = {int(bench_space)};",
                record=False,
            )
            or ""
        ).split(",")
        if x
    }
    want_solvers = {
        int(x)
        for x in (
            ctx.db.scalar(
                f"SELECT string_agg(solver_id::text, ',') FROM starexec.solver_assoc WHERE space_id = {int(personal)};",
                record=False,
            )
            or ""
        ).split(",")
        if x
    }
    got_benches, got_solvers = _listed_ids(out(0)), _listed_ids(out(1))
    cap.check(
        "6",
        "lsbenchmarks and lssolvers list what the space holds",
        "the ids printed by lsbenchmarks and lssolvers are exactly the bench_assoc / solver_assoc rows of the space",
        {"benchmarks": sorted(want_benches), "solvers": sorted(want_solvers)},
        {"benchmarks": sorted(got_benches), "solvers": sorted(got_solvers)},
        bool(want_benches) and got_benches == want_benches and got_solvers == want_solvers,
        ["space_primitives_page"],
    )

    solver_name = ctx.db.scalar(f"SELECT name FROM starexec.solvers WHERE id = {int(solver_id)};", record=False)
    cap.check(
        "7",
        "viewsolver prints the solver's attributes",
        "viewsolver prints no error and includes the solver's name as stored",
        {"contains": solver_name},
        {"client_output": out(2)[:300]},
        "ERROR" not in out(2) and solver_name is not None and solver_name in out(2),
        ["primitive_details_json"],
    )

    only, tree = _zip_names(space_zip), _zip_names(tree_zip)
    cap.check(
        "8",
        "getspace and getspacehierarchy download the space as a zip",
        "both commands print no error and each writes a readable, non-empty zip archive",
        {"space_zip": "non-empty", "hierarchy_zip": "non-empty"},
        {
            "space_entries": None if only is None else len(only),
            "hierarchy_entries": None if tree is None else len(tree),
            "outputs": [out(3)[:200], out(4)[:200]],
        },
        bool(only) and bool(tree) and "ERROR" not in out(3) and "ERROR" not in out(4),
        ["download"],
    )

    stored = ctx.db.scalar(f"SELECT first_name FROM starexec.users WHERE id={int(uid)};", record=False)
    restore, _ = _session(ctx, uid, [f"setfirstname val={first_name}"]) if first_name else ([], "")
    cap.check(
        "9",
        "setfirstname changes the stored first name",
        "setfirstname val=<name> prints no error and users.first_name becomes that name (restored afterwards)",
        {"first_name": new_name},
        {"first_name": stored, "client_output": out(5)[:200]},
        stored == new_name and "ERROR" not in out(5),
        ["edit_user_attr"],
    )
