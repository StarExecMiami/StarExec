"""43: the permissions chosen on the benchmark upload form reach the spaces the upload creates.

The form's permission checkboxes set the default permissions of every space an upload with
"convert" creates from the archive's directories. Each check grants an unusual set (add benchmarks
and remove solvers only) and reads back the created subspace's default permission row.

The two server paths are checked separately:
- 43.1, the multipart POST, which URL and Git uploads and StarexecCommand use;
- 43.2, the resumable session, which the page uses for every local file.

Each upload goes into a fresh parent space of its own. Both upload the archive capability 8 already
unpacked into the shared space, and "convert" names the new subspace after the archive's root
directory, so uploading into the shared space would leave siblings with the same name there.
"""

import math
import posixpath

from lib import endpoints as ep
from lib.db import literal
from lib.report import Blocked
from lib.steps import need_fixture, wait_upload

FLAGS = (
    "add_solver",
    "add_bench",
    "add_user",
    "add_space",
    "add_job",
    "remove_solver",
    "remove_bench",
    "remove_user",
    "remove_space",
    "remove_job",
)
GRANTED = {"add_bench", "remove_solver"}
# The upload form's checkbox names: the server tests the multipart form for their presence, and the
# page sends them, by name, in the session it creates.
FORM = {"add_bench": "addBench", "remove_solver": "removeSolver"}
WANT = {f: f in GRANTED for f in FLAGS}


def _own_parent(ctx, space, label):
    """A new child of the shared space for one upload to unpack into, so no two uploads share a parent."""
    name = ctx.name(label)
    r = ctx.owner().post(
        ep.path("add_space"),
        data={
            "parent": space,
            "name": name,
            "desc": "E2E upload permissions parent",
            "locked": "false",
            "sticky": "false",
            "addBench": "on",
            "addSpace": "on",
        },
    )
    sid = ctx.db.int(
        f"SELECT s.id FROM starexec.spaces s JOIN starexec.set_assoc sa ON sa.child_id = s.id"
        f" WHERE s.name = {literal(name)} AND sa.space_id = {int(space)};"
    )
    if not sid:
        raise Blocked(f"parent space {name} not created (HTTP {r.status_code})")
    return sid


def _created_permissions(ctx, space, newest):
    created = ctx.db.scalar(
        f"SELECT min(c.child_id) FROM starexec.set_assoc c WHERE c.space_id = {int(space)} "
        f"AND c.child_id > {int(newest)};",
        record=False,
    )
    if not created:
        return None, {}
    row = ctx.db.scalar(
        "SELECT "
        + " || ',' || ".join(f"p.{f}::text" for f in FLAGS)
        + " FROM starexec.spaces s JOIN starexec.permissions p ON p.id = s.default_permission "
        f"WHERE s.id = {int(created)};",
        record=False,
    )
    return created, (
        dict(zip(FLAGS, (v == "true" for v in row.split(",")))) if row else {}
    )


def _multipart(cap, ctx, space, processor, fixture):
    owner = ctx.owner()
    newest = ctx.db.int("SELECT coalesce(max(id), 0) FROM starexec.spaces;")
    with open(fixture["path"], "rb") as f:
        r = owner.post(
            ep.path("upload_benchmarks"),
            timeout=120,
            keep=["jobId", "status"],
            data=dict(
                {
                    "space": space,
                    "upMethod": "convert",
                    "benchType": processor,
                    "download": "true",
                    "localOrURLOrGit": "local",
                    "dependency": "false",
                    "linked": "false",
                    "depRoot": space,
                },
                **{FORM[k]: "on" for k in GRANTED},
            ),
            files={
                "benchFile": (
                    posixpath.basename(fixture["path"]),
                    f,
                    "application/x-tar",
                )
            },
        )
    job = (owner.json(r) or {}).get("jobId")
    done, state, _ = (
        wait_upload(ctx, owner, job, ctx.cfg.timeout("upload", 300))
        if job
        else (False, {}, 0)
    )
    created, got = _created_permissions(ctx, space, newest)
    cap.check(
        "1",
        "multipart upload: the form's permissions become the new subspace's default permissions",
        "POST upload_benchmarks with convert, granting add-benchmark and remove-solver only: the"
        " subspace created from the archive has exactly those two default permissions",
        {"default_permission": WANT},
        {
            "http": r.status_code,
            "upload_job": job,
            "upload_status": state.get("status"),
            "subspace": created,
            "default_permission": got,
        },
        done and got == WANT,
        ["add_space", "upload_benchmarks", "upload_job_status"],
    )


def _session(cap, ctx, space, processor, fixture):
    owner = ctx.owner()
    newest = ctx.db.int("SELECT coalesce(max(id), 0) FROM starexec.spaces;")
    with open(fixture["path"], "rb") as f:
        data = f.read()
    # The payload buildResumableUploadPayload() sends.
    payload = {
        "fileName": posixpath.basename(fixture["path"]),
        "totalBytes": len(data),
        "spaceId": int(space),
        "uploadMethod": "convert",
        "benchmarkTypeId": int(processor),
        "downloadable": True,
        "hasDependencies": False,
        "depRootSpaceId": None,
        "linked": False,
        "spacePermissions": sorted(FORM[k] for k in GRANTED),
    }
    r = owner.request(
        "POST", "/services/uploads/sessions", json=payload, keep=["id", "chunkSize"]
    )
    session = owner.json(r) or {}
    sid, size = session.get("id"), int(session.get("chunkSize") or 0)
    stored = (
        ctx.db.scalar(
            f"SELECT space_permissions FROM starexec.upload_sessions WHERE id = {int(sid)};",
            record=False,
        )
        if sid
        else None
    )
    job, done, state = None, False, {}
    if sid and size > 0:
        for i in range(math.ceil(len(data) / size)):
            owner.request(
                "PUT",
                f"/services/uploads/sessions/{int(sid)}/chunks/{i}",
                data=data[i * size : (i + 1) * size],
                headers={"Content-Type": "application/octet-stream"},
            )
        fin = owner.request(
            "POST",
            f"/services/uploads/sessions/{int(sid)}/finalize",
            keep=["status", "jobId", "errorMessage"],
        )
        fin_data = owner.json(fin) or {}
        job = fin_data.get("jobId")
        if not job and fin_data.get("status") not in ("COMPLETE", "FAILED", "ERROR", "CANCELLED"):
            fin_state = dict(fin_data)

            def _poll_finalize():
                sr = owner.get(
                    f"/services/uploads/sessions/{int(sid)}",
                    keep=["status", "jobId", "errorMessage"],
                )
                sd = owner.json(sr) or {}
                fin_state.update(sd)
                return (
                    bool(sd.get("jobId"))
                    or sd.get("status") in ("COMPLETE", "FAILED", "ERROR", "CANCELLED"),
                    sd.get("status"),
                )

            _, _, _ = ctx.wait(
                f"upload session {int(sid)} finalize",
                _poll_finalize,
                ctx.cfg.timeout("upload", 300),
                interval=1.0,
            )
            job = fin_state.get("jobId")
            if not job:
                state = fin_state
        if job:
            done, state, _ = wait_upload(
                ctx, owner, job, ctx.cfg.timeout("upload", 300)
            )
    created, got = _created_permissions(ctx, space, newest)
    cap.check(
        "2",
        "resumable upload: the form's permissions become the new subspace's default permissions",
        "create a session as the page does, granting add-benchmark and remove-solver only, upload"
        " the chunks and finalize: the session stores the choice, and the subspace created from the"
        " archive has exactly those two default permissions",
        {"stored": "addBench,removeSolver", "default_permission": WANT},
        {
            "http": r.status_code,
            "session": sid,
            "stored": stored,
            "upload_job": job,
            "upload_status": state.get("status"),
            "subspace": created,
            "default_permission": got,
        },
        done and stored == "addBench,removeSolver" and got == WANT,
        ["add_space", "upload_job_status"],
    )


def run_upload_space_permissions(cap, ctx):
    space, processor = ctx.state.need("space", "bench_processor")
    fixture = need_fixture(ctx, "e2e-axioms.tar")
    _multipart(cap, ctx, _own_parent(ctx, space, "perm_multipart"), processor, fixture)
    _session(cap, ctx, _own_parent(ctx, space, "perm_session"), processor, fixture)
