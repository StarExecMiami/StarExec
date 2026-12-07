"""45: every JSP page renders for the roles that may open it, and refuses the others.

JSPs compile on their first request, so a broken taglib, a missing class or an exception in a
scriptlet only shows when the page is loaded. This capability loads each page as the owner (an
ordinary user), as the admin and anonymously, which is the safety net for container upgrades
(the javax -> jakarta move in particular). It ports the page list of the legacy
GetPageTests sequence, which runs nowhere in CI.

"Renders" means: HTTP 200, a complete document (</html>), no StarExec error page
(class starexecErrorPage, public/messages/error.jsp) and no FORM login form. Tomcat answers an
anonymous request for a /secure page with the login form and a plain 200, so the status alone
proves nothing (see c37 check 4).
"""

from lib import endpoints as ep
from lib.http import Client

ERROR_MARKER = "starexecErrorPage"
LOGIN_MARKER = "j_security_check"


def _endpoint_key(page):
    """Registry key for a webapp-relative JSP path, e.g. secure/edit/solver.jsp -> jsp_secure_edit_solver."""
    return "jsp_" + page[: -len(".jsp")].replace("/", "_")


def _fetch(client, page, query):
    r = client.get(ep.path(_endpoint_key(page)), params=query, allow_redirects=False)
    body = r.text
    return {
        "status": r.status_code,
        "complete": page in TEXT_PAGES or "</html>" in body.lower(),
        "error_page": ERROR_MARKER in body,
        "login_form": LOGIN_MARKER in body,
    }


def _renders(seen):
    return (
        seen["status"] == 200
        and seen["complete"]
        and not seen["error_page"]
        and not seen["login_form"]
    )


def _refused(seen):
    return seen["status"] != 200 or seen["error_page"] or seen["login_form"]


def _ids(ctx):
    (
        owner,
        space,
        community,
        benchmarks,
        config_e,
        solver_e,
        job,
        bench_processor,
        settings,
    ) = ctx.state.need(
        "owner_user",
        "space",
        "community",
        "benchmarks",
        "config_e",
        "solver_e",
        "job_single",
        "bench_processor",
        "settings",
    )
    configs = sorted(set((ctx.state.get("job_single_configs") or {}).values())) or [
        config_e
    ]
    job_space = ctx.db.int(
        f"SELECT primary_space FROM starexec.jobs WHERE id={int(job)};"
    )
    pair = ctx.db.int(
        f"SELECT id FROM starexec.job_pairs WHERE job_id={int(job)} ORDER BY id LIMIT 1;"
    )
    bench_upload = ctx.db.int(
        f"SELECT COALESCE(MAX(id), 0) FROM starexec.benchmark_uploads WHERE user_id={int(owner)};"
    )
    return {
        "owner": int(owner),
        "space": int(space),
        "community": int(community),
        "benchmark": int(sorted(benchmarks.values())[0]),
        "config": int(config_e),
        "c1": int(configs[0]),
        "c2": int(configs[-1]),
        "solver": int(solver_e),
        "job": int(job),
        "job_space": int(job_space),
        "pair": int(pair),
        "bench_processor": int(bench_processor),
        "settings": int(settings),
        "queue": int(ctx.queue()),
        "bench_upload": int(bench_upload),
    }


def user_pages(i):
    """Pages the owner may open: (webapp path, query). Mirrors GetPageTests' positive user checks."""
    pages = [
        ("secure/explore/spaces.jsp", {}),
        ("secure/explore/communities.jsp", {}),
        ("secure/explore/cluster.jsp", {}),
        ("secure/explore/statistics.jsp", {}),
        ("secure/explore/reports.jsp", {}),
        ("secure/details/jobAttributes.jsp", {"id": i["job_space"]}),
        ("secure/details/solver.jsp", {"id": i["solver"]}),
        ("secure/edit/solver.jsp", {"id": i["solver"]}),
        ("secure/add/solver.jsp", {"sid": i["space"]}),
        ("secure/add/batchJob.jsp", {"sid": i["space"]}),
        ("secure/add/batchSpace.jsp", {"sid": i["space"]}),
        ("secure/add/space.jsp", {"sid": i["space"]}),
        ("secure/details/benchmark.jsp", {"id": i["benchmark"]}),
        ("secure/edit/benchmark.jsp", {"id": i["benchmark"]}),
        ("secure/add/benchmarks.jsp", {"sid": i["space"]}),
        ("secure/details/configuration.jsp", {"id": i["config"]}),
        ("secure/edit/configuration.jsp", {"id": i["config"]}),
        ("secure/add/configuration.jsp", {"sid": i["solver"]}),
        ("secure/add/picture.jsp", {"type": "solver", "Id": i["solver"]}),
        ("secure/edit/space.jsp", {"id": i["space"]}),
        ("secure/edit/spacePermissions.jsp", {"id": i["space"]}),
        ("secure/details/job.jsp", {"id": i["job"]}),
        ("secure/details/jobPanelView.jsp", {"spaceid": i["job_space"], "stage": 1}),
        (
            "secure/details/jobMatrixView.jsp",
            {"stage": 1, "jobSpaceId": i["job_space"]},
        ),
        (
            "secure/details/pairsInSpace.jsp",
            {
                "type": "solved",
                "configid": i["config"],
                "sid": i["job_space"],
                "stagenum": 1,
            },
        ),
        (
            "secure/details/solverComparison.jsp",
            {"sid": i["job_space"], "c1": i["c1"], "c2": i["c2"]},
        ),
        ("secure/details/pair.jsp", {"id": i["pair"]}),
        ("secure/edit/resubmitPairs.jsp", {"id": i["job"]}),
        ("secure/add/job.jsp", {"sid": i["space"]}),
        ("secure/add/jobPairs.jsp", {"jobId": i["job"]}),
        ("secure/add/quickJob.jsp", {"sid": i["space"]}),
        ("secure/details/recycleBin.jsp", {}),
        ("secure/details/user.jsp", {"id": i["owner"]}),
        ("secure/edit/account.jsp", {"id": i["owner"]}),
        ("secure/edit/defaultPrimitive.jsp", {"type": "solver", "id": i["settings"]}),
        (
            "secure/edit/defaultPrimitive.jsp",
            {"type": "benchmark", "id": i["settings"]},
        ),
        ("secure/help.jsp", {}),
        ("secure/edit/processBenchmarks.jsp", {"sid": i["space"]}),
        ("secure/details/solverconfigs.jsp", {"solverid": i["solver"], "limit": 100}),
    ]
    if i["bench_upload"]:
        pages.append(("secure/details/uploadStatus.jsp", {"id": i["bench_upload"]}))
    return pages


def admin_pages(i):
    """Admin-only pages: the admin opens each, the owner is refused each (GetPageTests:303-378)."""
    return [
        ("secure/admin/addUser.jsp", {}),
        ("secure/admin/assocCommunity.jsp", {"id": i["queue"]}),
        ("secure/admin/cluster.jsp", {}),
        ("secure/admin/community.jsp", {}),
        ("secure/admin/job.jsp", {}),
        ("secure/admin/logging.jsp", {}),
        ("secure/admin/moveNodes.jsp", {"id": i["queue"]}),
        ("secure/admin/queue.jsp", {}),
        ("secure/admin/permissions.jsp", {"id": i["owner"]}),
        ("secure/admin/starexec.jsp", {}),
        ("secure/admin/user.jsp", {}),
    ]


ADMIN_ALSO = [
    # Pages GetPageTests opened only as the admin: (page, id key, query parameter name).
    ("secure/edit/community.jsp", "community", "cid"),
    ("secure/edit/processor.jsp", "bench_processor", "id"),
]

# Pages that answer StarexecCommand with plain text rather than an HTML document.
TEXT_PAGES = {"secure/details/solverconfigs.jsp"}

PUBLIC_PAGES = ["public/password_reset.jsp", "public/registration.jsp"]

UNKNOWN_PAGE = "secure/details/fakewebpage.jsp"


def all_pages():
    """Every page this capability may request, for the registry test. Uses placeholder ids."""
    ids = {
        k: 1
        for k in (
            "owner",
            "space",
            "community",
            "benchmark",
            "config",
            "c1",
            "c2",
            "solver",
            "job",
            "job_space",
            "pair",
            "bench_processor",
            "settings",
            "queue",
            "bench_upload",
        )
    }
    pages = {p for p, _ in user_pages(ids)} | {p for p, _ in admin_pages(ids)}
    pages |= {p for p, _, _ in ADMIN_ALSO} | set(PUBLIC_PAGES)
    return sorted(pages)


def _sweep(client, pages):
    return {
        f"{p}?{'&'.join(f'{k}={v}' for k, v in q.items())}": _fetch(client, p, q)
        for p, q in pages
    }


def _bad(seen, predicate):
    return {k: v for k, v in seen.items() if not predicate(v)}


def run_jsp_render(cap, ctx):
    i = _ids(ctx)
    owner = ctx.owner()
    admin = ctx.admin()
    anon = Client(ctx.cfg.base_url, ctx.recorder, "anonymous-jsp")

    users = user_pages(i)
    admins = admin_pages(i)
    keys = sorted({_endpoint_key(p) for p in all_pages()})

    seen = _sweep(owner, users)
    bad = _bad(seen, _renders)
    cap.check(
        "1",
        "every user page renders for its owner",
        f"each of the {len(users)} pages GetPageTests opened as an ordinary user answers the owner with 200 and a"
        " complete document that is neither the StarExec error page nor the login form",
        {"failing": {}},
        {"pages": len(seen), "failing": bad},
        not bad,
        keys,
    )

    seen = _sweep(
        admin, admins + [(p, {param: i[k]}) for p, k, param in ADMIN_ALSO] + users[:5]
    )
    bad = _bad(seen, _renders)
    cap.check(
        "2",
        "every admin page renders for the admin",
        "the admin opens each admin page, the community and processor edit pages, and a sample of user"
        " pages, each with 200 and a complete document that is neither the error page nor the login form",
        {"failing": {}},
        {"pages": len(seen), "failing": bad},
        not bad,
        keys,
    )

    seen = _sweep(owner, admins)
    bad = _bad(seen, _refused)
    cap.check(
        "3",
        "an ordinary user is refused every admin page",
        f"for each of the {len(admins)} admin pages the owner gets a status other than 200, the error page or"
        " the login form -- never the page itself",
        {"rendered": {}},
        {"pages": len(seen), "rendered": bad},
        not bad,
        keys,
    )

    seen = _sweep(anon, users)
    bad = {
        k: v
        for k, v in seen.items()
        if not (v["login_form"] or v["status"] in (302, 401, 403))
    }
    cap.check(
        "4",
        "an anonymous client gets the login form for every secure page",
        "each user page requested without a session answers with the FORM login page (or a redirect or"
        " refusal), never the page",
        {"not_login": {}},
        {"pages": len(seen), "not_login": bad},
        not bad,
        keys,
    )

    seen = {
        who: _fetch(c, UNKNOWN_PAGE, {})
        for who, c in (("owner", owner), ("admin", admin))
    }
    cap.check(
        "5",
        "a JSP that does not exist is not served",
        "secure/details/fakewebpage.jsp answers both the owner and the admin with a status other than 200",
        {"status": "not 200"},
        seen,
        all(v["status"] != 200 for v in seen.values()),
        [_endpoint_key(UNKNOWN_PAGE)],
    )

    seen = {p: _fetch(anon, p, {}) for p in PUBLIC_PAGES}
    bad = _bad(
        seen, lambda v: v["status"] == 200 and v["complete"] and not v["error_page"]
    )
    cap.check(
        "6",
        "the public password reset and registration pages render without a session",
        "public/password_reset.jsp and public/registration.jsp answer an anonymous client with 200 and a"
        " complete document that is not the error page",
        {"failing": {}},
        {"pages": len(seen), "failing": bad},
        not bad,
        [_endpoint_key(p) for p in PUBLIC_PAGES],
    )

    seen = {
        "wrong type": _fetch(
            owner,
            "secure/edit/defaultPrimitive.jsp",
            {"type": "wrong", "id": i["settings"]},
        ),
        "missing id": _fetch(
            owner, "secure/edit/defaultPrimitive.jsp", {"type": "benchmark", "id": -1}
        ),
    }
    cap.check(
        "7",
        "invalid parameters are refused, not rendered",
        "secure/edit/defaultPrimitive.jsp with an unknown type, or with id -1, does not render the page",
        {"refused": True},
        seen,
        all(_refused(v) for v in seen.values()),
        [_endpoint_key("secure/edit/defaultPrimitive.jsp")],
    )
    anon.close()
