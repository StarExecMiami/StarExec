"""Regression tests for the chart and CI workflow hardening invariants."""

import re
import subprocess
import unittest
from pathlib import Path

import yaml


ROOT = Path(__file__).resolve().parents[2]
CHART = "charts/starexec"
WORKFLOWS = ROOT / ".github" / "workflows"
PINNED_SHA = re.compile(r"^[^@]+@[0-9a-f]{40}(?:\s+#.*)?$")


def render(values=None, namespace="starexec", extra=()):
    cmd = ["helm", "template", "starexec", CHART, "--namespace", namespace]
    if values is not None:
        cmd += ["-f", f"{CHART}/{values}"]
    cmd += list(extra)
    result = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True)
    if result.returncode != 0:
        raise AssertionError(result.stderr)
    return [doc for doc in yaml.safe_load_all(result.stdout) if doc]


def render_error(values, namespace, extra):
    cmd = ["helm", "template", "starexec", CHART, "--namespace", namespace,
           "-f", f"{CHART}/{values}", *extra]
    result = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True)
    if result.returncode == 0:
        raise AssertionError("expected helm template to fail")
    return result.stderr


def kind(docs, name):
    return next(doc for doc in docs if doc.get("kind") == name)


def workflow(name):
    return yaml.load((WORKFLOWS / name).read_text(), Loader=yaml.BaseLoader)


class HelmChartHardeningTest(unittest.TestCase):
    def test_migration_hook_does_not_use_the_chart_service_account(self):
        docs = render("values-kubernetes.yaml")
        job = next(
            doc for doc in docs
            if doc.get("kind") == "Job"
            and "pre-install" in doc["metadata"]["annotations"].get("helm.sh/hook", "")
        )
        self.assertNotIn(
            "serviceAccountName",
            job["spec"]["template"]["spec"],
        )

    def test_migration_hook_has_lower_weight_credentials_secret(self):
        docs = render(
            extra=[
                "--set", "postgres.host=db.example.com",
                "--set", "postgres.allowInsecureDevCredentials=true",
                "--set", "postgres.password=preflight",
                "--set", "postgres.rootPassword=preflight",
            ]
        )
        secret = next(
            doc for doc in docs
            if doc.get("kind") == "Secret"
            and "pre-install" in doc["metadata"].get("annotations", {}).get("helm.sh/hook", "")
        )
        hook = secret["metadata"]["annotations"]
        self.assertEqual(hook["helm.sh/hook"], "pre-install,pre-upgrade")
        self.assertLess(
            int(hook["helm.sh/hook-weight"]),
            -5,
        )
        job = next(
            doc for doc in docs
            if doc.get("kind") == "Job"
            and "pre-install" in doc["metadata"]["annotations"].get("helm.sh/hook", "")
        )
        refs = {
            env["valueFrom"]["secretKeyRef"]["name"]
            for env in job["spec"]["template"]["spec"]["containers"][0]["env"]
            if "valueFrom" in env and "secretKeyRef" in env["valueFrom"]
        }
        self.assertEqual(refs, {secret["metadata"]["name"]})

    def test_kubernetes_data_pvc_name_prefers_the_existing_claim(self):
        docs = render(
            "values-kubernetes.yaml",
            extra=[
                "--set", "kubernetes.dataPvc.name=",
                "--set", "kubernetes.dataPvc.existingClaim=my-existing-pvc",
            ],
        )
        deployment = kind(docs, "Deployment")
        volumes = {
            volume["name"]: volume
            for volume in deployment["spec"]["template"]["spec"]["volumes"]
        }
        self.assertEqual(
            volumes["data"]["persistentVolumeClaim"]["claimName"], "my-existing-pvc"
        )
        env = {
            item["name"]: item.get("value")
            for item in deployment["spec"]["template"]["spec"]["containers"][0]["env"]
        }
        self.assertEqual(env["STAREXEC_K8S_DATA_PVC"], "my-existing-pvc")
        claims = {
            doc["metadata"]["name"] for doc in docs
            if doc.get("kind") == "PersistentVolumeClaim"
        }
        self.assertNotIn("my-existing-pvc", claims)
        self.assertNotIn("starexec-dev-data", claims)

    def test_node_manager_cluster_resources_include_release_namespace(self):
        first = render("values-kubernetes.yaml", namespace="ns-a")
        second = render("values-kubernetes.yaml", namespace="ns-b")
        names = {
            doc["metadata"]["name"]
            for doc in first
            if doc.get("kind") in ("ClusterRole", "ClusterRoleBinding")
            and "node-manager" in doc["metadata"]["name"]
        }
        self.assertEqual(names, {"starexec-ns-a-node-manager"})
        other = {
            doc["metadata"]["name"]
            for doc in second
            if doc.get("kind") in ("ClusterRole", "ClusterRoleBinding")
            and "node-manager" in doc["metadata"]["name"]
        }
        self.assertEqual(other, {"starexec-ns-b-node-manager"})

    def test_persistence_disabled_renders_no_claims_and_empty_dir_volumes(self):
        docs = render("values-ci.yaml")
        self.assertFalse([doc for doc in docs if doc.get("kind") == "PersistentVolumeClaim"])
        deployment = kind(docs, "Deployment")
        volumes = {
            volume["name"]: volume
            for volume in deployment["spec"]["template"]["spec"]["volumes"]
        }
        for name in ("data", "sandbox", "backend", "work", "postgres-data"):
            self.assertIn("emptyDir", volumes[name])
            self.assertNotIn("persistentVolumeClaim", volumes[name])

    def test_kubernetes_native_requires_persistence_or_existing_claim(self):
        stderr = render_error(
            "values-kubernetes.yaml", "starexec",
            ["--set", "persistence.enabled=false"],
        )
        self.assertIn("persistence.enabled must be true", stderr)
        docs = render(
            "values-kubernetes.yaml",
            extra=[
                "--set", "persistence.enabled=false",
                "--set", "kubernetes.dataPvc.existingClaim=my-existing-pvc",
            ],
        )
        self.assertFalse(
            [doc for doc in docs if doc.get("kind") == "PersistentVolumeClaim"]
        )


class WorkflowHardeningTest(unittest.TestCase):
    def test_release_preflight_lints_a_renderable_profile(self):
        steps = workflow("release-preflight.yml")["jobs"]["preflight"]["steps"]
        run = next(
            step["run"] for step in steps
            if step.get("name") == "Chart lints and every CI profile renders"
        )
        self.assertIn(
            "helm lint charts/starexec -f charts/starexec/values-local-dev.yaml",
            run,
        )

    def test_maven_test_actions_are_pinned_to_commit_shas(self):
        wf = workflow("maven-test.yml")
        for job in wf["jobs"].values():
            for step in job.get("steps", []):
                uses = step.get("uses")
                if uses:
                    self.assertRegex(uses, PINNED_SHA, f"unpinned action: {uses}")
        for job in wf["jobs"].values():
            for step in job.get("steps", []):
                if (step.get("uses") or "").startswith("actions/checkout@"):
                    self.assertEqual(
                        step.get("with", {}).get("persist-credentials"), "false"
                    )

    def test_secret_scan_verifies_the_download_and_drops_git_credentials(self):
        wf = workflow("secret-scan.yml")
        self.assertEqual(wf["permissions"], {"contents": "read"})
        steps = wf["jobs"]["gitleaks"]["steps"]
        checkout = next(step for step in steps if step.get("name") == "Checkout code")
        self.assertEqual(checkout["with"]["persist-credentials"], "false")
        self.assertRegex(checkout["uses"], PINNED_SHA)
        upload = next(step for step in steps if step.get("name") == "Upload SARIF report")
        self.assertRegex(upload["uses"], PINNED_SHA)
        run = next(step for step in steps if step.get("name") == "Run gitleaks")
        self.assertIn("sha256sum -c -", run["run"])
        checksum = run["env"]["GITLEAKS_SHA256"]
        self.assertRegex(checksum, re.compile(r"^[0-9a-f]{64}$"))
        self.assertIn("$GITLEAKS_SHA256", run["run"])

    def test_job_runner_scans_gate_publication_and_push_follows_scan(self):
        wf = workflow("job-runner-publish.yml")
        job = wf["jobs"]["build"]
        steps = job["steps"]
        names = [step.get("name") for step in steps]
        local = next(step for step in steps if step.get("name") == "Build image locally")
        self.assertEqual(local["with"]["load"], "true")
        self.assertEqual(local["with"]["push"], "false")
        scan = next(
            step for step in steps
            if step.get("name") == "Scan image for vulnerabilities"
        )
        pr_gate = next(
            step for step in steps
            if step.get("name") == "Gate pull request image on vulnerabilities"
        )
        gate = next(
            step for step in steps
            if step.get("name") == "Gate image publication on vulnerabilities"
        )
        push = next(step for step in steps if step.get("name") == "Build and push image")
        head = next(
            step for step in steps
            if step.get("name") == "Publish latest tag from the branch head"
        )
        metadata = next(
            step for step in steps
            if step.get("name") == "Extract metadata for Docker"
        )
        self.assertEqual(pr_gate["with"]["exit-code"], "1")
        self.assertEqual(gate["with"]["exit-code"], "1")
        self.assertLess(names.index(local["name"]), names.index(scan["name"]))
        self.assertLess(names.index(scan["name"]), names.index(gate["name"]))
        self.assertLess(names.index(gate["name"]), names.index(push["name"]))
        self.assertLess(names.index(metadata["name"]), names.index(push["name"]))
        self.assertLess(names.index(push["name"]), names.index(head["name"]))
        self.assertNotIn("value=latest", metadata["with"]["tags"])
        self.assertIn("COMMIT_SHA", head["env"])
        self.assertIn("docker buildx imagetools create", head["run"])


if __name__ == "__main__":
    unittest.main()
