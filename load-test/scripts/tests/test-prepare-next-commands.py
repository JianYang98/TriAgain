import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest


PREPARE = Path(__file__).resolve().parents[1] / "prepare"


class PrepareNextCommandsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.home = Path(directory.name)
        self.bin = self.home / "bin"
        self.log_root = self.home / "logs"
        self.config = self.home / "prepare.json"
        self.config.write_text(json.dumps({
            "host": "localhost",
            "port": 5432,
            "database": "triagain_test",
            "user": "prepare_user",
            "schema": "public",
            "allowed_hosts": ["localhost"],
            "sslmode": "disable",
            "log_root": str(self.log_root),
        }))
        self.write_command("bin/psql", "printf '%s\\n' PREPARE_COMMIT_CONFIRMED")

    def write_command(self, path, command):
        script = self.home / path
        script.parent.mkdir(parents=True, exist_ok=True)
        script.write_text("#!/bin/sh\n" + command + "\n")
        script.chmod(0o700)

    def prepare(self, python_options=(), *, rps=150, requests=1200, capacity=10, extra=("--warmup",), env=None):
        command = [sys.executable, *python_options, str(PREPARE), "--config", str(self.config),
                   "--rps", str(rps), "--capacity", str(capacity), "--requests", str(requests), *extra]
        result = subprocess.run(command, text=True, capture_output=True,
                                env={**os.environ, "HOME": str(self.home), "PATH": str(self.bin), **(env or {})})
        return result.returncode, result.stdout, result.stderr

    def test_success_prints_runnable_blocks_with_the_same_conditions(self):
        code, output, errors = self.prepare()
        self.assertEqual((code, errors), (0, ""))
        run_env = output.splitlines()[-1]
        self.assertRegex(run_env, r"^TARGET_RPS=150 REQUESTS=1200 RUN_ID=\d{8}-\d{6}-rps150-cap10-warmup$")
        run_id = run_env.split("RUN_ID=")[1]
        app_block, runner_block = re.findall(r"(?m)^\(\n[\s\S]*?^\)$", output)
        self.assertIn(f"[수집기 창 · 앱 EC2 · {run_id}]", output)
        self.assertIn(f"[k6 부하 테스트 창 · 러너 EC2 · {run_id}]", output)

        log_path, = sorted(self.log_root.glob("prepare/*.log"))
        log = log_path.read_text()
        self.assertIn(f"크루 준비 완료\n로그: {log_path}\n\n{run_env}\n\n------\n", log)
        self.assertNotIn("수집기 창", log)
        self.assertNotIn("k6 부하 테스트 창", log)

        self.write_command("load-test/collectors/collect", 'printf "collect %s\\n" "$*"')
        self.write_command("triagain-k6/load-test/scripts/run-rps-join-test.sh",
                           'printf "k6 %s %s %s %s %s\\n" '
                           '"$RUN_ID" "$TARGET_RPS" "$REQUESTS" "$DETAIL" "$BASE_URL"')
        runner_env = {"BASE_URL": "https://app.example.invalid", "TOKENS_FILE": "/tmp/test-tokens.csv",
                      "PRE_VUS": "200", "SESSION_DATE": "20261118"}
        app = self.run_block(app_block, {"APP_CONTAINER": "app-test"})
        self.assertEqual(app.returncode, 0, app.stderr)
        self.assertEqual(app.stdout.splitlines(), [
            "수집 대상 컨테이너: app-test", f"collect on --run-id {run_id} --container app-test",
        ])
        runner = self.run_block(runner_block, runner_env)
        self.assertEqual(runner.returncode, 0, runner.stderr)
        self.assertEqual(runner.stdout.splitlines(), [
            "k6 대상 앱: https://app.example.invalid", f"k6 {run_id} 150 1200 1 https://app.example.invalid",
        ])

        shell_only_base_url = self.run_block(
            f"BASE_URL='{runner_env['BASE_URL']}'\n{runner_block}",
            {name: value for name, value in runner_env.items() if name != "BASE_URL"},
        )
        self.assertEqual(shell_only_base_url.returncode, 0, shell_only_base_url.stderr)
        self.assertEqual(shell_only_base_url.stdout, runner.stdout)

        empty_base_url = self.run_block(runner_block, {**runner_env, "BASE_URL": ""})
        self.assertNotEqual(empty_base_url.returncode, 0)
        self.assertIn("export BASE_URL=", empty_base_url.stderr)
        self.assertEqual(empty_base_url.stdout, "")

        for setting in ("APP_CONTAINER", *runner_env):
            with self.subTest(missing=setting):
                if setting == "APP_CONTAINER":
                    block, env = app_block, {}
                else:
                    block = runner_block
                    env = {name: value for name, value in runner_env.items() if name != setting}
                result = self.run_block(block, env)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(setting, result.stderr)
                self.assertEqual(result.stdout, "")

    def run_block(self, block, env):
        return subprocess.run(["/bin/bash"], input=block, text=True, capture_output=True,
                              env={"HOME": str(self.home), "PATH": "/usr/bin:/bin", **env})

    def test_rejects_less_than_one_second_of_requests_before_psql(self):
        psql_called = self.home / "psql-called"
        self.write_command("bin/psql", f': > "{psql_called}"')
        code, output, errors = self.prepare(rps=100, requests=99)
        self.assertEqual((code, output), (2, ""))
        self.assertIn("최소 100건", errors)
        self.assertIn("99건", errors)
        self.assertFalse(psql_called.exists())
        self.assertFalse(self.log_root.exists())

    def test_accepts_one_second_of_requests(self):
        code, output, errors = self.prepare(rps=100, requests=100)
        self.assertEqual((code, errors), (0, ""))
        self.assertIn("TARGET_RPS=100 REQUESTS=100 ", output)

    def test_capacity_limit_is_checked_before_psql(self):
        code, output, errors = self.prepare(capacity=10_000)
        self.assertEqual((code, errors), (0, ""))
        self.assertIn("크루 정원: 10000명", output)

        psql_called = self.home / "psql-called"
        self.write_command("bin/psql", f': > "{psql_called}"')
        code, output, errors = self.prepare(capacity=10_001)
        self.assertEqual((code, output), (2, ""))
        self.assertIn("1~10000", errors)
        self.assertFalse(psql_called.exists())

    def test_unconfirmed_commit_prints_no_commands(self):
        self.write_command("bin/psql", "printf '%s\\n' PREPARE_COMMIT_ATTEMPT")
        code, output, errors = self.prepare()
        self.assertEqual((code, output), (1, ""))
        self.assertIn("DB 반영 불명", errors)
        self.assertNotIn("수집기 창", errors)
        self.assertNotIn("k6 부하 테스트 창", errors)

    def test_commit_with_log_sync_failure_prints_no_commands(self):
        inject_log_failure = """
import runpy
import sys
from unittest.mock import patch

with patch("os.fsync", side_effect=[None, OSError("log sync failed")]):
    runpy.run_path(sys.argv.pop(1), run_name="__main__")
"""
        code, output, errors = self.prepare(("-c", inject_log_failure))
        self.assertEqual((code, output), (3, ""))
        self.assertIn("커밋은 확인됐지만 결과 로그 기록 실패", errors)
        self.assertNotIn("수집기 창", errors)
        self.assertNotIn("k6 부하 테스트 창", errors)

    def setup_redis(self):
        self.docker_calls = self.home / "docker-calls"
        self.psql_called = self.home / "psql-called"
        self.init_calls = self.home / "init-calls"
        self.redis_config = self.home / "load-test/redis-experiment.json"
        self.redis_config.parent.mkdir()
        self.redis_config.write_text(json.dumps(
            {"host": "192.0.2.10", "port": 6380, "namespace": "prodexp", "run_id": "r1"}))
        lua = self.home / "redis-exp/src/main/resources/redis/crew-join/initialize-crew-join.lua"
        lua.parent.mkdir(parents=True)
        lua.touch()
        (self.bin / "bash").symlink_to("/bin/bash")
        self.write_command("bin/jq", "exit 0")
        self.write_command("bin/psql", f': > "{self.psql_called}"\nprintf "%s\\n" PREPARE_COMMIT_CONFIRMED')
        self.write_docker()
        self.write_init("exit 0")

    def write_docker(self, ping="echo PONG", pending="echo 0", processing="echo 0"):
        self.write_command("bin/docker", f"""printf '%s\\n' "$*" >> "{self.docker_calls}"
case "$*" in
  *" PING") {ping} ;;
  *":pending") {pending} ;;
  *":processing") {processing} ;;
esac""")

    def write_init(self, command):
        self.write_command("redis-exp/scripts/crew-join-redis.sh",
                           f"""printf '%s\\n' "$*" "$REDIS_CLI" "$PSQL" \\
  "$PGHOST|$PGPORT|$PGUSER|$PGDATABASE|$PGSSLMODE|$PGOPTIONS|$PGPASSFILE|$PGHOSTADDR" >> "{self.init_calls}"
{command}""")

    def test_without_redis_never_touches_redis(self):
        calls = self.home / "docker-calls"
        self.write_command("bin/docker", f': > "{calls}"')
        code, output, errors = self.prepare()
        self.assertEqual((code, errors), (0, ""))
        self.assertNotIn("Redis", output)
        self.assertFalse(calls.exists())

    def test_redis_initializes_the_committed_crew_then_prints_commands(self):
        self.setup_redis()
        cli = "docker exec -i redis-cli redis-cli --raw -e -h 192.0.2.10 -p 6380 -n 0"
        for extra in (("--redis",), ("--redis", "--warmup")):
            with self.subTest(extra=extra):
                for path in (self.init_calls, self.docker_calls):
                    path.unlink(missing_ok=True)
                for path in self.log_root.glob("prepare/*.log"):
                    path.unlink()  # 같은 초에 다시 실행해도 크루 ID 중복 가드에 걸리지 않게
                code, output, errors = self.prepare(extra=extra, env={"PGHOSTADDR": "192.0.2.99"})
                self.assertEqual((code, errors), (0, ""))
                crew_id = re.search(r"크루 ID: (\S+)", output).group(1)
                self.assertTrue(self.init_calls.exists(), "Redis init이 호출되지 않았다")
                self.assertEqual(self.init_calls.read_text().splitlines(), [
                    f"init prodexp r1 {crew_id}", cli, "psql -w",
                    'localhost|5432|prepare_user|triagain_test|disable|-c search_path="public"|'
                    f"{self.home}/.pgpass|",
                ])
                prefix = "triagain:crew-join:{prodexp:r1}"
                check = [f"{cli[7:]} {command}" for command in
                         ("PING", f"LLEN {prefix}:pending", f"LLEN {prefix}:processing")]
                self.assertEqual(self.docker_calls.read_text().splitlines(), check * 2)
                self.assertIn("Redis init: 성공", output)
                self.assertIn("k6 부하 테스트 창", output)
                self.assertEqual("-warmup" in output.splitlines()[-1], "--warmup" in extra)

    def assert_stops_before_database(self, message, python_options=()):
        code, output, errors = self.prepare(python_options, extra=("--redis",))
        self.assertEqual((code, output), (2, ""), errors)
        self.assertIn(message, errors)
        self.assertFalse(self.psql_called.exists())
        self.assertFalse(self.init_calls.exists())
        self.assertFalse(self.log_root.exists())

    def test_redis_ping_failure_stops_before_database(self):
        self.setup_redis()
        self.write_docker(ping="echo refused >&2; exit 1")
        self.assert_stops_before_database("Redis 서버에 연결할 수 없습니다")
        inject = """
import runpy
import subprocess
import sys
from unittest.mock import patch

with patch("subprocess.run", side_effect=subprocess.TimeoutExpired("docker", 10)):
    runpy.run_path(sys.argv.pop(1), run_name="__main__")
"""
        self.assert_stops_before_database("10초 안에 응답이 없습니다", ("-c", inject))

    def test_redis_leftover_queue_stops_before_database(self):
        self.setup_redis()
        for queue in ("pending", "processing"):
            with self.subTest(queue=queue):
                self.write_docker(**{queue: "echo 1"})
                self.assert_stops_before_database(f":{queue}")

    def test_redis_invalid_config_stops_before_database(self):
        self.setup_redis()
        valid = json.loads(self.redis_config.read_text())
        for broken in ({"host": "redis.example.invalid"}, {"host": 1}, {"port": "6379"}, {"port": True},
                       {"port": 65536}, {"namespace": "a b"}, {"run_id": ""}, {"password": "x"}):
            with self.subTest(broken=broken):
                self.redis_config.write_text(json.dumps({**valid, **broken}))
                self.assert_stops_before_database("Redis")
        self.redis_config.write_text("{")
        self.assert_stops_before_database("Redis 설정 파일")
        self.redis_config.unlink()
        self.assert_stops_before_database("Redis 설정 파일")

    def test_redis_missing_tool_stops_before_database(self):
        self.setup_redis()
        for path in ("bin/bash", "bin/docker", "bin/jq", "redis-exp/scripts/crew-join-redis.sh",
                     "redis-exp/src/main/resources/redis/crew-join/initialize-crew-join.lua"):
            with self.subTest(missing=path):
                target, hidden = self.home / path, self.home / "hidden"
                target.rename(hidden)
                self.assert_stops_before_database(target.name)
                hidden.rename(target)

    def assert_redis_failure_is_logged(self, state, python_options=()):
        for path in self.log_root.glob("prepare/*.log"):
            path.unlink()
        code, output, errors = self.prepare(python_options, extra=("--redis",))
        self.assertEqual((code, output), (4, ""), errors)
        log_path, = self.log_root.glob("prepare/*.log")
        result = log_path.read_text().split("\n\n")[1]
        self.assertRegex(result, r"(?m)^실행 ID: \d{8}-\d{6}-rps150-cap10$")
        self.assertRegex(result, r"(?m)^크루 ID: dbb-\d{8}-\d{6}$")
        self.assertIn(f"\n결과: DB 커밋 확인 / Redis init {state}\n", result)
        self.assertIn("triagain:crew-join:{prodexp:r1}", result)
        for text in (errors, log_path.read_text()):
            self.assertNotIn("run-rps-join-test.sh", text)
            self.assertNotIn("TARGET_RPS=", text)
            self.assertNotIn("preflight", text)

    def test_redis_failure_before_any_write_is_logged_as_failed(self):
        self.setup_redis()
        for reason in ("CONNECTION: Redis PING failed", "init crew dbb-1: ALREADY_EXISTS_OR_PARTIAL (stopped)",
                       "init crew dbb-1: INVALID_INPUT (stopped)"):
            with self.subTest(reason=reason):
                self.write_init(f"echo '{reason}' >&2; exit 4")
                self.assert_redis_failure_is_logged("실패")
        with self.subTest("커밋 후 큐 재확인"):
            self.init_calls.unlink()
            self.psql_called.unlink()
            self.write_docker(processing=f'if [ -e "{self.psql_called}" ]; then echo 1; else echo 0; fi')
            self.assert_redis_failure_is_logged("실패")
            self.assertFalse(self.init_calls.exists())

    def test_redis_ambiguous_failure_is_logged_as_unknown(self):
        self.setup_redis()
        self.write_init("echo 'Server closed the connection' >&2; exit 1")
        self.assert_redis_failure_is_logged("결과 불명")
        for error in ("subprocess.TimeoutExpired('init', 60)", "KeyboardInterrupt()"):
            with self.subTest(error=error):
                inject = f"""
import runpy
import subprocess
import sys
from unittest.mock import patch

real_run = subprocess.run

def run(command, **options):
    if command[0] == "bash":
        raise {error}
    return real_run(command, **options)

with patch("subprocess.run", run):
    runpy.run_path(sys.argv.pop(1), run_name="__main__")
"""
                self.assert_redis_failure_is_logged("결과 불명", ("-c", inject))


if __name__ == "__main__":
    unittest.main()
