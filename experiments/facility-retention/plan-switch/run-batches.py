"""Run the 4-worker, fixed-query batch comparison in one randomized JVM session."""
import argparse
from collections import Counter
import csv
from pathlib import Path
import shutil
import subprocess
import tempfile

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path, help='new TSV path (partial rows survive failures)')
    args = parser.parse_args()
    output = args.output.resolve()
    partial = output.with_suffix('.partial.tsv')
    if output.exists() or partial.exists():
        parser.error('choose a new output path')
    bench = Path(__file__).resolve().parents[1]
    backend = bench.parents[1] / 'backend'
    sizes = (64, 128, 256, 500)
    samples = Counter()
    with tempfile.TemporaryDirectory() as directory, partial.open('x', newline='') as stream:
        sources = Path(directory)
        for name in ('FacilityRetentionBenchmark.java', 'RetentionProfile.java', 'RetentionRevision.java'):
            shutil.copy2(bench / name, sources / name)
        command = [
            './gradlew', '--offline', '--console=plain', '-I', str(bench / 'benchmark.gradle'),
            f'-PbenchSource={sources}', '-PbenchMode=facility', '-PbenchScale=4',
            '-PbenchWorkers=4', '-PbenchRounds=10', '-Pbench.variants=candidate',
            '-PbenchBatches=64,128,256,500', '-PbenchSeed=20261211', 'benchmarkFacilityRetention',
        ]
        writer = None
        with subprocess.Popen(command, cwd=backend, stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, text=True) as process:
            for line in process.stdout:
                print(line, end='', flush=True)
                if not line.startswith('BENCH '):
                    continue
                row = dict(item.split('=', 1) for item in line.split()[1:])
                if writer is None:
                    writer = csv.DictWriter(stream, fieldnames=list(row), delimiter='\t', lineterminator='\n')
                    writer.writeheader()
                writer.writerow(row)
                stream.flush()
                samples[int(row['round']), int(row['batch'])] += 1
            if process.wait():
                raise SystemExit(f'benchmark failed; retained {partial}')
    expected = Counter((rep, size) for rep in range(11) for size in sizes)
    if samples != expected:
        raise SystemExit(f'incomplete or duplicated samples; retained {partial}')
    with partial.open() as stream:
        for row in csv.DictReader(stream, delimiter='\t'):
            required = {'mode':'facility', 'expired':'4200', 'workers':'4', 'variant':'candidate',
                        'preserved':'32', 'published':'24', 'rows':'12600', 'retries':'0', 'deadlocks':'0'}
            if any(row[name] != value for name, value in required.items()):
                raise SystemExit(f'integrity failure at round {row["round"]}, batch {row["batch"]}; retained {partial}')
    partial.rename(output)

if __name__ == '__main__':
    main()
