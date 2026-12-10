"""Compile once against the merged backend test classpath, then run each independent MySQL DB."""
import argparse
import os
from pathlib import Path
import subprocess

SOURCE = Path(__file__).resolve().parent
PACKAGE = Path("backend/src/main/java/com/runnershigh/service/retention/StudyRetentionCleanup.java")
ORIGINAL = "07310d73e9f602bbbc17b36e41ae52e658dec2d0"
ENTRY = "com.runnershigh.service.retention.DailyStudy"


def main():
    parser = argparse.ArgumentParser(__doc__)
    parser.add_argument("operation", choices=("build", "run"))
    parser.add_argument("--repo", type=Path, required=True)
    parser.add_argument("--build", type=Path, required=True)
    parser.add_argument("--classpath", type=Path, required=True)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--variant", choices=("original", "fixed"), default="original")
    parser.add_argument("--percent", type=int, choices=(100, 10), default=100)
    parser.add_argument("--rep", type=int, default=1)
    parser.add_argument("--days", type=int, choices=range(1, 11), default=10)
    parser.add_argument("--instrumentation", choices=("trace", "control"), default="trace")
    args = parser.parse_args()
    build = args.build.resolve()
    cp = args.classpath.read_text().strip()
    java_dir = Path(os.environ["JAVA_HOME"], "bin")
    merged = build / "merged"
    old = build / "original"
    if args.operation == "build":
        for path in (merged, old):
            path.mkdir(parents=True, exist_ok=True)
        subprocess.run([java_dir / "javac", "-cp", cp, "-d", merged, args.repo / PACKAGE,
                        SOURCE / "DailyStudy.java", SOURCE / "DailyFixture.java"], check=True)
        original = build / "old-source" / PACKAGE.name
        original.parent.mkdir(exist_ok=True)
        with original.open("wb") as dest:
            subprocess.run(["git", "-C", args.repo, "show", f"{ORIGINAL}:{PACKAGE}"], stdout=dest, check=True)
        subprocess.run([java_dir / "javac", "-cp", cp, "-d", old, original], check=True)
        return
    if args.output is None:
        parser.error("run requires --output")
    elements = ([os.fspath(old)] if args.variant == "original" else []) + [os.fspath(merged), cp]
    subprocess.run([java_dir / "java", "-Xms256m", "-Xmx1024m", "-cp", os.pathsep.join(elements), ENTRY,
                    args.output.resolve(), args.variant, str(args.percent), str(args.rep), str(args.days), args.instrumentation], check=True)


if __name__ == "__main__":
    main()
