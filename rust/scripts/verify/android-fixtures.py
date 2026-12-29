"""验证 Android 主机测试会读取变更后的双库响应，不修改原始测试数据。"""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

COMPOSE = Path(__file__).resolve().parents[3] / "compose"
CASE = "KotlinCategoryResponseIntegrationTest.directoryRefreshAfterRustCategoryCommands"


def verify(source, target, gradle_options):
    for backend in ("sqlite", "postgresql"):
        (target / backend).mkdir()
        shutil.copyfile(source / backend / "category-commands.json", target / backend / "category-commands.json")

    def run():
        return subprocess.run(
            ["./gradlew", *gradle_options, ":shared:testAndroidHostTest", "--tests", CASE],
            cwd=COMPOSE, env=dict(os.environ, FT_PAGE_FIXTURES=str(target)),
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        )

    def require_pass():
        result = run()
        if result.returncode:
            raise SystemExit(result.stdout[-2000:])

    require_pass()
    sample = target / "sqlite" / "category-commands.json"
    sample.write_text("{}")
    result = run()
    if not result.returncode:
        raise SystemExit("分类响应已损坏，测试仍然通过")
    if not any(CASE.split(".")[-1] in line and "FAILED" in line for line in result.stdout.splitlines()):
        raise SystemExit(result.stdout[-2000:])
    shutil.copyfile(source / "sqlite" / sample.name, sample)
    require_pass()
    print("双库响应正常时通过，损坏后失败，恢复后通过")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("-I", "--init-script", type=Path)
    args = parser.parse_args()
    options = ["--offline"] if args.offline else []
    if args.init_script:
        options.extend(["--init-script", str(args.init_script.resolve())])
    with tempfile.TemporaryDirectory() as temp:
        verify(Path(os.environ["FT_PAGE_FIXTURES"]), Path(temp), options)
