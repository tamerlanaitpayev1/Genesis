#!/usr/bin/env python3
"""Offline JDK 21/JUnit validation using existing project caches and explicit class files.

This fallback changes no permissions and installs nothing. A JSR199 file manager
reads an explicit index of authorized class files instead of canonicalizing classpath
directories. It also avoids javac --release (ct.sym ZipFS). Runtime uses directories.
All generated files and temporary test data stay in a NEW workspace runs directory.
"""
from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
import time
import zipfile

MODULES = ("simulation-core", "persistence", "experiments")
DEPENDENCIES = (
    ("com.google.code.gson", "gson", "2.10.1"),
    ("org.junit.jupiter", "junit-jupiter-api", "5.11.4"),
    ("org.junit.jupiter", "junit-jupiter-engine", "5.11.4"),
    ("org.junit.jupiter", "junit-jupiter-params", "5.11.4"),
    ("org.junit.platform", "junit-platform-commons", "1.11.4"),
    ("org.junit.platform", "junit-platform-engine", "1.11.4"),
    ("org.junit.platform", "junit-platform-launcher", "1.11.4"),
    ("org.opentest4j", "opentest4j", "1.3.0"),
    ("org.apiguardian", "apiguardian-api", "1.1.2"),
)


def digest(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def within(path: Path, root: Path) -> Path:
    resolved = path.resolve()
    if not resolved.is_relative_to(root) or resolved == root:
        raise ValueError(f"Refusing a path outside the workspace: {path}")
    return resolved


def dump(path: Path, value: object) -> None:
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def extract_dependency(jar: Path, destination: Path) -> int:
    destination.mkdir()
    count = 0
    with zipfile.ZipFile(jar) as archive:
        members = archive.infolist()
        if len(members) > 20000 or sum(m.file_size for m in members) > 64 * 1024 * 1024:
            raise ValueError(f"Unexpectedly large cached dependency: {jar}")
        names: set[str] = set()
        for member in members:
            name = PurePosixPath(member.filename.replace("\\", "/"))
            if name.is_absolute() or ".." in name.parts or any(":" in part for part in name.parts):
                raise ValueError(f"Unsafe archive member: {member.filename}")
            if (member.external_attr >> 16) & 0o170000 == 0o120000:
                raise ValueError(f"Linked archive member: {member.filename}")
            if not name.parts:
                continue
            canonical = str(name).casefold()
            if canonical in names:
                raise ValueError(f"Duplicate archive member: {member.filename}")
            names.add(canonical)
            target = within(destination.joinpath(*name.parts), destination)
            if member.is_dir():
                target.mkdir(parents=True, exist_ok=True)
            else:
                target.parent.mkdir(parents=True, exist_ok=True)
                with archive.open(member) as source, target.open("xb") as output:
                    shutil.copyfileobj(source, output)
                count += 1
    return count


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", default="runs/direct-validation-" + dt.datetime.now().strftime("%Y%m%d-%H%M%S"))
    parser.add_argument("--timeout-seconds", type=int, default=600, help="Per process wall time cap, 10..1800")
    parser.add_argument("--test-modules", nargs="+", choices=MODULES, default=list(MODULES),
                        help="Explicit JUnit module selection; all modules are still compiled. Default: all.")
    args = parser.parse_args()
    if not 10 <= args.timeout_seconds <= 1800:
        parser.error("timeout-seconds must be 10..1800")
    if len(args.test_modules) != len(set(args.test_modules)):
        parser.error("test-modules must not repeat a module")
    root = Path(__file__).resolve().parent.parent
    output = within(root / args.out, root)
    runs = within(root / "runs", root)
    if not output.is_relative_to(runs) or output == runs:
        parser.error("Output must be a new child directory of workspace runs/")
    output.mkdir(parents=True, exist_ok=False)
    started = time.monotonic()
    manifest: dict[str, object] = {
        "format": "genesis-direct-headless-validation-v2", "status": "RUNNING",
        "started_utc": dt.datetime.now(dt.timezone.utc).isoformat(), "modules": MODULES,
        "requested_test_modules": args.test_modules,
        "unselected_test_modules": [module for module in MODULES if module not in args.test_modules],
        "python": sys.version, "python_executable": sys.executable,
        "network": False, "permission_changes": False, "jvm_heap_max_mib": 512,
        "active_processor_count": 2, "parallel_tests": False,
        "compiler_mode": "JDK 21 JSR199 explicit class-file index; -source/-target 21; -proc:none",
        "dependencies": [], "commands": [], "sources": [], "compilations": [],
    }
    dump(output / "manifest.json", manifest)
    try:
        jdks = sorted((root / ".tools").glob("jdk-21*/bin/javac.exe"))
        if len(jdks) != 1:
            raise ValueError("Expected exactly one existing workspace JDK 21; nothing will be installed")
        javac = jdks[0]
        java = javac.with_name("java.exe")
        if not java.is_file():
            raise FileNotFoundError(java)
        temp = within(output / "tmp", root)
        temp.mkdir()
        environment = os.environ.copy()
        environment.update({"TEMP": str(temp), "TMP": str(temp)})
        # Inherited tool injection could change the bounded/local execution contract.
        for variable in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH"):
            environment.pop(variable, None)

        def run(name: str, command: list[str]) -> None:
            print(f"[{name}] starting", flush=True)
            record: dict[str, object] = {"name": name, "argv": command}
            manifest["commands"].append(record)
            before = time.monotonic()
            with (output / (name + ".log")).open("wb") as log:
                try:
                    result = subprocess.run(command, cwd=root, env=environment, stdin=subprocess.DEVNULL,
                                            stdout=log, stderr=subprocess.STDOUT, timeout=args.timeout_seconds,
                                            check=False, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
                    record["exit_code"] = result.returncode
                except subprocess.TimeoutExpired:
                    record["timeout"] = True
                    raise
                finally:
                    record["wall_seconds"] = time.monotonic() - before
                    dump(output / "manifest.json", manifest)
            print(f"[{name}] exit={result.returncode}, seconds={record['wall_seconds']:.2f}", flush=True)
            if result.returncode:
                raise RuntimeError(f"{name} failed with exit {result.returncode}; see {output / (name + '.log')}")

        run("javac-version", [str(javac), "-J-Xmx512m", "-J-XX:ActiveProcessorCount=2", "-version"])
        version = (output / "javac-version.log").read_text(encoding="utf-8", errors="replace")
        if not re.search(r"javac 21(?:\.|\s)", version):
            raise ValueError("This runner requires JDK 21 exactly")
        manifest["jdk_version"] = version.strip()
        dependencies = within(root / "runs/local-validation-deps" / output.name, root)
        dependencies.mkdir(parents=True, exist_ok=False)
        cache = root / ".tools/gradle-user-home/caches/modules-2/files-2.1"
        dep_paths: list[Path] = []
        for group, artifact, version in DEPENDENCIES:
            candidates = sorted((cache / group / artifact / version).glob(f"*/{artifact}-{version}.jar"))
            if len(candidates) != 1:
                raise ValueError(f"Missing or ambiguous already-cached dependency: {group}:{artifact}:{version}")
            jar = candidates[0]
            directory = within(dependencies / f"{artifact}-{version}", root)
            count = extract_dependency(jar, directory)
            dep_paths.append(directory)
            manifest["dependencies"].append({"coordinate": f"{group}:{artifact}:{version}",
                                             "source": str(jar.relative_to(root)), "sha256": digest(jar),
                                             "directory": str(directory.relative_to(root)), "files": count})
        bins: dict[tuple[str, str], Path] = {}
        for module in MODULES:
            for kind in ("main", "test"):
                directory = within(output / "classes" / module / kind, root)
                directory.mkdir(parents=True)
                bins[module, kind] = directory
        main_paths = [bins[module, "main"] for module in MODULES]
        test_paths = [bins[module, "test"] for module in MODULES]

        compiler = within(output / "classes/compiler", root)
        compiler.mkdir()
        adapter_source = root / "scripts/LocalJavaCompiler.java"
        manifest["sources"].append({"path": str(adapter_source.relative_to(root)), "sha256": digest(adapter_source)})
        run("compile-local-compiler", [str(javac), "-J-Xmx512m", "-J-XX:ActiveProcessorCount=2",
                                      "-J-Djava.io.tmpdir=" + str(temp), "-encoding", "UTF-8",
                                      "-source", "21", "-target", "21", "-proc:none",
                                      "-d", str(compiler), str(adapter_source)])

        def compile_sources(name: str, sources: list[Path], destination: Path, classpath: list[Path]) -> None:
            if not sources:
                raise ValueError(f"No Java sources for {name}")
            for source in sources:
                manifest["sources"].append({"path": str(source.relative_to(root)), "sha256": digest(source)})
            # Index unnamed-classpath classes explicitly; no Java directory or JAR discovery.
            # These exact cached dependencies have no versioned implementation classes.
            indexed: dict[str, Path] = {}
            for directory in classpath:
                for item in sorted(directory.rglob("*.class")):
                    relative = item.relative_to(directory)
                    if relative.name == "module-info.class" or "META-INF" in relative.parts:
                        continue
                    binary_name = ".".join(relative.with_suffix("").parts)
                    if binary_name in indexed:
                        raise ValueError(f"Ambiguous compiler dependency: {binary_name}")
                    indexed[binary_name] = within(item, root)
            class_index = output / (name + "-classes.tsv")
            class_index.write_text("".join(f"{binary}\t{path}\n" for binary, path in sorted(indexed.items())),
                                   encoding="utf-8")
            source_list = output / (name + "-sources.txt")
            source_list.write_text("".join(str(source) + "\n" for source in sources), encoding="utf-8")
            manifest["compilations"].append({"name": name, "source_count": len(sources),
                                              "classpath_count": len(indexed),
                                              "classpath_index_sha256": digest(class_index),
                                              "source_list_sha256": digest(source_list)})
            run(name, [str(java), "-Xmx512m", "-XX:ActiveProcessorCount=2", "-Dfile.encoding=UTF-8",
                       "-Djava.io.tmpdir=" + str(temp), "-classpath", str(compiler), "LocalJavaCompiler",
                       str(class_index), str(source_list), str(destination)])

        test_classes: list[str] = []
        module_tests: dict[str, list[str]] = {module: [] for module in MODULES}
        for kind in ("main", "test"):
            for module in MODULES:
                source_root = root / module / "src" / kind / "java"
                sources = sorted(source_root.rglob("*.java"))
                compile_sources(f"compile-{module}-{kind}", sources, bins[module, kind], dep_paths + main_paths + test_paths)
                resource_root = root / module / "src" / kind / "resources"
                if resource_root.exists():
                    for resource in sorted(resource_root.rglob("*")):
                        if resource.is_file():
                            target = within(bins[module, kind] / resource.relative_to(resource_root), root)
                            target.parent.mkdir(parents=True, exist_ok=True)
                            with resource.open("rb") as source, target.open("xb") as destination:
                                shutil.copyfileobj(source, destination)
                            manifest["sources"].append({"path": str(resource.relative_to(root)), "sha256": digest(resource)})
                if kind == "test":
                    for source in sources:
                        content = source.read_text(encoding="utf-8-sig")
                        if re.search(r"@(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b", content):
                            package = re.search(r"^\s*package\s+([\w.]+)\s*;", content, re.MULTILINE)
                            if not package:
                                raise ValueError(f"Cannot identify test package: {source}")
                            selector = package[1] + "." + source.stem
                            test_classes.append(selector)
                            module_tests[module].append(selector)
        if len(test_classes) != len(set(test_classes)) or not test_classes:
            raise ValueError("Missing or duplicate source-derived test selectors")
        runner = within(output / "classes/runner", root)
        runner.mkdir()
        compile_sources("compile-validation-runners", [root / "scripts/LocalJUnitLauncher.java",
                                                       root / "scripts/SocialDiskValidation.java"],
                        runner, dep_paths + main_paths)
        manifest["class_outputs"] = [{"path": str(path.relative_to(root)), "sha256": digest(path)}
                                     for path in sorted((output / "classes").rglob("*.class"))]
        selectors = output / "test-classes.txt"
        selectors.write_text("\n".join(test_classes) + "\n", encoding="utf-8")
        runtime_cp = os.pathsep.join(map(str, main_paths + dep_paths))
        (output / "runtime-classpath.txt").write_text(runtime_cp + "\n", encoding="utf-8")
        base_java = [str(java), "-Xmx512m", "-XX:ActiveProcessorCount=2", "-Dfile.encoding=UTF-8",
                     "-Djava.io.tmpdir=" + str(temp)]
        dump(output / "runtime-command.json", base_java + ["-classpath", runtime_cp])
        smoke_cp = os.pathsep.join(map(str, [runner] + main_paths + dep_paths))
        dump(output / "disk-smoke-command.json", base_java + ["-classpath", smoke_cp, "SocialDiskValidation"])
        full_cp = os.pathsep.join(map(str, [runner] + main_paths + test_paths + dep_paths))
        manifest["test_class_count"] = len(test_classes)
        dump(output / "junit-command.json", base_java + ["-classpath", full_cp, "LocalJUnitLauncher"])
        for module in MODULES:
            selected = output / (module + "-test-classes.txt")
            selected.write_text("\n".join(module_tests[module]) + "\n", encoding="utf-8")
        for module in args.test_modules:
            selected = output / (module + "-test-classes.txt")
            run("junit-" + module, base_java + ["-classpath", full_cp, "LocalJUnitLauncher",
                                              str(selected), str(output / ("junit-" + module))])
        manifest["status"] = "PASSED" if len(args.test_modules) == len(MODULES) else "SELECTED_TESTS_PASSED"
        return 0
    except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired, zipfile.BadZipFile) as failure:
        manifest["status"] = "FAILED"
        manifest["failure"] = str(failure)
        print(f"Validation stopped: {failure}", file=sys.stderr, flush=True)
        return 1
    finally:
        manifest["wall_seconds"] = time.monotonic() - started
        dump(output / "manifest.json", manifest)
        print(f"Artifacts: {output}", flush=True)


if __name__ == "__main__":
    raise SystemExit(main())
