"""Build repository research documentation from audited browser evidence."""

import argparse
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
LOCAL = ROOT / ".local/vision-classifiers-v1"
AXES = ["person_visible", "head_down", "phone_interaction", "reading_or_writing"]
LABELS = {
    "mobilenetv3_small_100-mlp": "MobileNetV3-Small + MLP / FP32",
    "efficientnet_b0-mlp": "EfficientNet-B0 + MLP / FP32",
    "mobilenetv3_small_100-mlp-fp16": "MobileNetV3-Small + MLP / FP16",
    "efficientnet_b0-mlp-fp16": "EfficientNet-B0 + MLP / FP16",
    "tinyclip-vit8m16-zero-shot-fp32": "TinyCLIP / 고정 문구",
    "tinyclip-vit8m16-mlp-fp32": "TinyCLIP + 학습 MLP",
    "yolo26-features-mlp32": "YOLO det·pose + MLP32",
}
PRIMARY = ["mobilenetv3_small_100-mlp", "efficientnet_b0-mlp",
           "tinyclip-vit8m16-zero-shot-fp32", "tinyclip-vit8m16-mlp-fp32", "yolo26-features-mlp32"]


def table(headers, rows):
    return "\n".join(["| " + " | ".join(headers) + " |", "| " + " | ".join(["---"] * len(headers)) + " |"] +
                     ["| " + " | ".join(map(str, row)) + " |" for row in rows])


def size(value):
    return f"{value / 1_000_000:.2f}MB"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, default=ROOT / "docs/reports/web-vision-classifier-results.md")
    args = parser.parse_args()
    summary_path = LOCAL / "analysis/summary.json"
    data = json.loads(summary_path.read_text())
    models = {model["modelId"]: model for model in data["models"]}
    if set(models) != set(LABELS):
        raise ValueError("All seven actual WASM variants required before preparing the final report")
    quality_tables = {}
    for split in ["external-human", "evaluation", "external-synthetic"]:
        quality_tables[split] = table(["방식", "사람 보임", "머리 숙임", "휴대전화 사용", "읽기·필기"],
            [[LABELS[key]] + [f"{models[key]['metricsBySplit'][split][axis]['correct']}/{models[key]['metricsBySplit'][split][axis]['known']}" for axis in AXES]
             for key in PRIMARY])
    resource_rows, memory_rows = [], []
    for key in LABELS:
        m = models[key]
        inf, end = m["timings"]["inferenceMs"], m["timings"]["endToEndMs"]
        resource_rows.append([LABELS[key], size(m["modelBytes"]), size(m["modelPlusRuntimeBytes"]),
             f"{inf['p50Ms']:.1f} / {inf['p95Ms']:.1f}", f"{end['p50Ms']:.1f} / {end['p95Ms']:.1f}",
             f"{m['preparation']['prepareMs']:.1f}"])
        by_stage = {x["stage"]: x["userAgentSpecificMemory"] for x in m["memory"]}
        values = [size(by_stage[stage]["bytes"]) if by_stage[stage]["status"] == "measured" else "미확보/timeout"
                  for stage in ["baseline", "after_prepare", "after_runs", "after_release"]]
        memory_rows.append([LABELS[key], *values])
    resource_table = table(["방식", "모델 파일 합계", "실제 요청 runtime 포함 파일 합계", "모델 연산 p50/p95 ms", "사진 읽기 포함 전체 p50/p95 ms", "준비 ms"], resource_rows)
    memory_table = table(["방식", "준비 전", "준비 후", "실행 후", "Worker 해제 후"], memory_rows)
    parity = table(["방식", "동일 입력 tensor", "native→웹 logit 최대 차이", "판정 차이"],
        [[LABELS[key], f"{models[key]['referenceComparison']['inputExactMatch']}/28",
          f"{models[key]['referenceComparison']['sameInputMaxAbsLogitDifference']:.6g}",
          models[key]['referenceComparison']['predictionMismatchCount']] for key in LABELS])
    raw = table(["방식", "원문 JSON"], [[LABELS[key], f"[{models[key]['runId']}](../../.local/vision-classifiers-v1/web-runner/{models[key]['runId']}.json)"] for key in LABELS])
    yolo = models["yolo26-features-mlp32"]
    repeat_changes = sum(m["repetitionPredictionChanges"] for m in models.values())
    if repeat_changes:
        raise ValueError("Repetition variability requires explicit prose update")
    protocol_digest = hashlib.sha256((LOCAL / "protocol/experiment-plan.md").read_bytes()).hexdigest()
    additional_text = ""
    additional_path = LOCAL / "analysis/additional-comparisons.json"
    if additional_path.exists():
        specifications = json.loads(additional_path.read_text())
        additions = []
        for entry in specifications["comparisons"]:
            extra = json.loads(Path(entry["summaryPath"]).read_text())
            for field in ["datasetManifest", "combinedModelManifest"]:
                if extra[field]["sha256"] != data[field]["sha256"]:
                    raise ValueError(f"Additional comparison {field} changed")
            if extra["frozenBrowserSource"] != data["frozenBrowserSource"]:
                raise ValueError("Additional comparison browser source changed")
            additions.extend((entry["purpose"], extra["measuredProvider"], m) for m in extra["models"])
        timing_rows, quality_rows = [], []
        for purpose, provider, m in additions:
            inf, end = m["timings"]["inferenceMs"], m["timings"]["endToEndMs"]
            ref = m["referenceComparison"]
            timing_rows.append([purpose, LABELS[m["modelId"]], provider,
                size(m["modelBytes"]), size(m["modelPlusRuntimeBytes"]),
                f"{inf['p50Ms']:.2f}/{inf['p95Ms']:.2f}", f"{end['p50Ms']:.2f}/{end['p95Ms']:.2f}",
                f"{ref['inputExactMatch']}/28", ref["predictionMismatchCount"],
                f"{ref['sameInputMaxAbsLogitDifference']:.6g}"])
            for split in ["external-human", "evaluation", "external-synthetic"]:
                axes = m["metricsBySplit"][split]
                quality_rows.append([LABELS[m["modelId"]], provider, split] +
                    [f"{axes[axis]['correct']}/{axes[axis]['known']}" for axis in AXES])
        additional_text = "\n## 추가 측정과 GPU 정합성\n\n"
        additional_text += ("아래는 주 WASM588회와 분리한 추가 배치입니다. 같은28장을 재사용하며 품질 표본 수를 늘리지 않습니다. "
            "같은 provider 안의 재측정도 첫 원문을 대체하지 않습니다. 정합성 차이는 native와 다른 관찰을 낸 고유사진 수입니다.\n\n")
        additional_text += table(["목적", "방식", "provider", "모델 파일", "runtime 포함 파일", "연산 p50/p95 ms", "전체 p50/p95 ms", "동일 입력", "판정 차이 사진", "logit 최대 차이"], timing_rows)
        additional_text += "\n\n" + table(["방식", "provider", "split", "사람", "머리", "전화", "읽기"], quality_rows)
        gpu_failures = [m for purpose, provider, m in additions if provider == "webgpu" and m["referenceComparison"]["predictionMismatchCount"]]
        if gpu_failures:
            additional_text += ("\n\n**GPU 정합성 실패를 실행 성공으로 채택하지 않았습니다.** "
                "EfficientNet FP16 WebGPU는 형식상 completed/84행 ok였지만 모든 사진에 같은 네 logit을 반환했습니다. "
                "사람no·머리no·전화yes·읽기yes가 고정됐고 native와28장 모두 달랐습니다. "
                "이 경로의 약6ms는 유효한 모델 가속 성능으로 추천하지 않습니다. 원인은 아직 확정하지 않았으며 현재 FP16 GPU 경로는 제외합니다. "
                "FP32 GPU도 별도 표의 입력·판정 정합성을 통과한 경우에만 실행 후보로 봅니다.\n")
        gpu_passes = [m for purpose, provider, m in additions if provider == "webgpu" and not m["referenceComparison"]["predictionMismatchCount"]]
        if gpu_passes:
            additional_text += ("\nFP32 GPU 통과는 이 데스크톱의 해당 export·ORT 버전에 한정됩니다. "
                "GPU adapter/device 이름·VRAM·operator별 배치는 수집하지 않았습니다. "
                "기록된 executionProviders=[webgpu]와 fallback=false는 요청 세션 경로이며 모든 내부 kernel의 GPU 배치를 입증하지 않습니다. "
                "WASM FP16과 GPU FP32 파일의 용량·배포 경로를 구분해야 합니다.\n")
        additional_memory = []
        for purpose, provider, m in additions:
            stages = {x["stage"]: x["userAgentSpecificMemory"] for x in m["memory"]}
            additional_memory.append([LABELS[m["modelId"]], provider] +
                [size(stages[stage]["bytes"]) if stages[stage]["status"] == "measured" else "미확보/timeout"
                 for stage in ["baseline", "after_prepare", "after_runs", "after_release"]])
        additional_text += "\n추가 배치의 페이지/Worker 경계 메모리 추정값이며 GPU VRAM/전체 RAM/peak가 아닙니다.\n\n"
        additional_text += table(["방식", "provider", "준비 전", "준비 후", "실행 후", "해제 후"], additional_memory) + "\n"
        for purpose, provider, repeated in additions:
            if provider != "wasm":
                continue
            original = models[repeated["modelId"]]
            additional_text += (f"\nTinyCLIP 고정 문구의 최초/재측정 연산 p50은 {original['timings']['inferenceMs']['p50Ms']:.2f}/"
                f"{repeated['timings']['inferenceMs']['p50Ms']:.2f}ms입니다. "
                "두 독립 배치를 합쳐 가장 빠른 값만 선택하거나 MLP 학습의 속도 효과로 해석하지 않았습니다. "
                "순서 교차·부하 통제의 반복 시험은 미수행이며 시간 차이의 원인은 미확정입니다.\n")
        additional_text += "\n" + table(["목적", "원문"], [[purpose,
            f"[{m['runId']}](../../.local/vision-classifiers-v1/web-runner/{m['runId']}.json)"] for purpose, provider, m in additions])
        additional_text += "\n\n[추가 측정 목록](../../.local/vision-classifiers-v1/analysis/additional-comparisons.json).\n"
    text = f'''# 공개 모델 행동 분류기 비교 및 추천

2026-10-12(KST) · 로컬 연구 결과. 새 공개 모델 조사·합성 사진 생성·행동 head 학습·실제 Chrome 웹 시험을 수행했습니다. 운영 모델·백엔드 선정과 실제 학생 태블릿 검증은 미확정입니다. 독립 검증·최종 리뷰 결과는 마지막의 근거 기록에 연결합니다.

**다음 실제 사진 학습의 1차 후보는 EfficientNet-B0 + 작은 행동 분류기입니다.** 모델을 FP16으로 내보내면 약8.39MB이며 새 합성 평가에는 잘 맞았지만, 기존 사용자 정답 4장의 읽기·필기는 2/4였습니다. 즉시 운영 판정에 쓸 수준을 입증하지 못했습니다. 최소 다운로드·연산 비교 기준은 MobileNetV3-Small, 학습 없이 문구를 바꿔 시험할 예비 방식은 TinyCLIP입니다. YOLO 좌표 조합은 읽기·필기 일반화와 총 연산 비용 때문에 현재 과제의 우선순위를 낮춥니다.

## 무엇을 실행했는가

| 방식 | 사진을 처리하는 과정 | 학습한 부분 | 무료 공개 이용 근거 |
| --- | --- | --- | --- |
| MobileNetV3-Small + MLP | 사진 → 이미지 특징1024개 → 행동4축 | 고정 encoder 뒤 MLP128, 131,716개 파라미터 | timm 가중치·코드 Apache-2.0 |
| EfficientNet-B0 + MLP | 사진 → 이미지 특징1280개 → 행동4축 | 고정 encoder 뒤 MLP128, 164,484개 파라미터 | timm 가중치·코드 Apache-2.0 |
| TinyCLIP 고정 문구 | 사진 → 이미지 벡터512개 → 사전 문구와 유사도 | 행동 학습 없음, 고정16문구·threshold0.5 | 원저자와 변환 모델 MIT |
| TinyCLIP + MLP | 사진 → 이미지 벡터512개 → 행동4축 | 고정 encoder 뒤 MLP128, 66,180개 파라미터 | 원저자와 변환 모델 MIT |
| YOLO det·pose + MLP32 | 사진 → 물체·관절 숫자78개 → 행동4축 | MLP32, 2,660개 파라미터 | 앞단 YOLO AGPL-3.0 조건부 |

원래 ImageNet 모델에는 학생 행동4축 라벨이 없습니다. 사전 학습된 사진 특징 추출기는 유지하고 이번 합성 학습 데이터로 새 head만 학습했습니다. YOLO는 몸 관절과 사람·전화·책 위치를 추출하며, 분류기에 전달하는 것은 점과 선을 그린 이미지가 아니라 **좌표·bbox·검출 신뢰도·손목과 물체 거리 등의 숫자78개**입니다. 검출기와 head 모두 같은 브라우저에서 로컬 실행됩니다. 앞단이 놓친 물체나 시각적 세부 정보는 숫자 head가 복원하지 못합니다.

```mermaid
flowchart LR
    A[카메라 사진] --> B[YOLO 물체·관절 검출]
    B --> C[좌표·점수 숫자78개]
    C --> D[작은 행동 분류기]
    A --> E[MobileNet 또는 EfficientNet]
    E --> F[이미지 특징과 행동 분류기]
    D --> G[사진에서 보이는 네 관찰]
    F --> G
```

Vision AI는 이미지 분석 역할, 로컬 AI는 기기 안에서 실행하는 위치를 뜻합니다. 별도의 Gemma 같은 언어모델을 뒤에 반드시 붙일 필요가 없습니다. 직접 사진 분류는 encoder와 head를 ONNX 한 파일로 합쳐 실행합니다. TinyCLIP도 문장을 생성하는 VLM이 아닙니다. 고정 문구의 텍스트 벡터는 개발 환경에서 한 번 계산하여, 학생 브라우저에는 약33MB 이미지 모델과 고정 투영값만 전달합니다.

## 데이터와 시험의 범위

- 새 사진80개는 독서실 자리의 태블릿 카메라가 학생 얼굴·상체·손·책상을 보는 구도로 생성했습니다. 다섯4×4 원본 board는 서로 다른 generation family로 취급했습니다. 같은 board의16tiles를 독립 촬영 세션16개로 세지 않습니다. 모든 인물은 허구의 성인으로 생성했습니다.
- train48장/3families, validation16장/1family, 새 evaluation16장/1family로 분리했습니다. 좌우 반전·밝기0.9/1.1 변형은 train에만 적용했습니다. 동일 group·이미지 SHA의 split 중복은 없으며 verifier가 원본 crop/픽셀도 대조했습니다.
- 생성 지시와 실제 사진을 시각적으로 대조해 새 라벨을 출력 전에 고정했습니다. 합성 라벨은 agent 참조이며 사람 정답/실제 학생 정답이 아닙니다. 빈 자리·모호한 머리 방향은 head_down=unknown으로 분모에서 제외했습니다.
- 기존 사용자 정답4장과 기존 생성 참조8장은 학습·threshold·head 선택에 쓰지 않고 각각 별도 외부 비교로 보존했습니다. 과거 후보 시험에서 이미 봤던 사진으로, 새로운 실서비스 학생 검증셋이 아닙니다.
- 축은 사람 보임/머리 숙임/휴대전화 사용/읽기·필기 네 개이며 각각 yes/no/unknown입니다. 사진의 머리 숙임을 집중도 저하·수면·학습 성과로 해석하지 않습니다. 이번 head에는 예측의 unknown 보류 정책이 구현되지 않았습니다.
- 실제 웹 품질은 모델별 고유28장의 첫 반복만 사용합니다. 각 모델84회=28장×3회는 지연·반복 안정성 측정입니다. 일곱precision/mode 변형 합계588회이며 새로운 평가 사진588개가 아닙니다. zero tensor 워밍업 기록14개와 첫 YOLO 특징 추출92회는 품질 분모에서 제외합니다. YOLO 조합은 한 워밍업 기록 안에서 여러 graph를 실행하므로 기록 수를 graph 실행 수로 해석하지 않습니다.

## 기존 사용자 정답 4장

일치/N입니다. 사진은 현장 운영 데이터가 아니며 N=4는 매우 작습니다. FP16 두 CNN은 이번 웹4장과 두 합성 평가에서도 FP32와 같은 판정을 냈습니다.

{quality_tables['external-human']}

train의 다수 라벨만 항상 답하는 기준은 **사람4/4, 머리2/4, 전화3/4, 읽기3/4**입니다. 단순 3/4가 유효한 행동 인식을 입증하지 않습니다. TinyCLIP의 두 방식과 YOLO head는 이4장에서 전화 사용을 모두 no로 답해 **유일한 전화 양성 사진016을 놓쳤습니다**. TinyCLIP 학습 MLP는 세 행동을4장 모두 no로 답해 같은 다수 라벨 기준에 머물렀습니다.

MobileNet은 읽기4/4지만 전화가 없는 사진014/015를 사용 중으로 잘못 판정하고 머리 숙임은4장 전부 반대로 답했습니다. EfficientNet은 전화 양성016을 맞히고14/15를 전화 no로 구분했지만, 읽지 않는 사진014/015를 읽기로 답했습니다. 이 서로 다른 실패를 보고 축별로 모델을 섞은 새 앙상블을 만들거나 검증 완료라고 주장하지 않았습니다. 그런 선택은 새 독립 holdout이 필요합니다.

## 새 생성 평가 16장

머리 숙임의 알려진 참조는11개입니다. 네 개 빈 자리와 모호한 한 개의 머리 참조를 제외한 분모입니다. 다른 축은16개입니다.

{quality_tables['evaluation']}

train 다수 라벨 기준은 **12/16 · 8/11 · 12/16 · 11/16**입니다. 여러 후보가 이 기준을 넘었지만, 독립 evaluation family는1개라 실제 학교·인물·좌석의 일반화를 의미하지 않습니다. EfficientNet과 YOLO head의 높은 합성 일치와 기존 사용자 사진의 오답 차이를 함께 봐야 합니다.

## 이전 생성 참조 8장

이전 원본·참조를 보존한 보조 시험입니다. 빈 자리의 head 참조가unknown이라 N=7입니다.

{quality_tables['external-synthetic']}

합성 참조와의 일치율을 사람 정답과 합산하지 않았습니다. 모델 전체 반복에서 첫 회차 대비 행동 판정 변화는0이며, 일관된 오답도 반복됐습니다.

## 웹 실행 비용

실제 Chrome155/macOS, Apple M5 Pro·물리 RAM24GiB, Worker, WASM CPU1스레드입니다. 브라우저의 deviceMemory=16GiB는 반올림 힌트이며 실제 RAM24GiB와 다릅니다. ONNX Runtime Web은 pinned `{models[PRIMARY[0]]['runtime']['version']}`이고 CPU native 검증은 ORT1.31.0입니다. 실제 사용 파일의 SHA를 원문에 보존했습니다.

MB는1,000,000bytes입니다. 파일 합계는 다운로드/저장에 필요한 자산의 크기이며 인터넷 cold-download 시간을 측정한 값이 아닙니다. 공통으로 **실제 요청된 runtime 세 파일 합계27,032,763B**를 포함했습니다. manifest의 모든 runtime variant를 합치지 않았으며, 모델별 전체실행 p50/p95는 성공84회에서 계산했습니다.

{resource_table}

FP16은 파일 크기 절감이며 이번 WASM에서 속도 개선은 거의 없었습니다. 숫자를16bit로 표현하는 방식이고 INT8/INT4 정수 양자화 시험은 이번에 하지 않았습니다. 두 CNN의 native92개와 웹28개에서 판정은 유지됐지만 logit 자체는 동일하지 않았습니다.

주 표의 지연은 모델마다 순차 수행한 한 배치의 측정입니다. 실행 순서 무작위화·CPU 경쟁 부하·전원 상태·온도 통제를 하지 않았으므로 서로 다른 배치의 차이를 모델 구조만의 효과라고 단정하지 않습니다. 특히 TinyCLIP 두 방식의 backbone579개 node와 공통 initializer186개는 bytes가 같지만 최초 zero-shot/MLP 지연은 약254/66ms이고 전처리 지연도 차이가 났습니다. 구조·코드만으로 원인을 확인하지 못해 같은 zero-shot을 추가 측정했고, 추가 표에 양쪽 기록을 보존합니다.

YOLO의 tiny head 자체는11,951B이나 앞단 두 모델22,067,813B가 필요합니다. 전체 모델은22,079,764B입니다. YOLO의 `preprocessMs`는 앞단 추론까지 포함하므로 `inferenceMs`와 더해 전체를 계산하지 않았습니다. 전체는 별도 endToEndMs를 사용했습니다. 검출+pose p50 `{yolo['timings']['yoloInferenceMs']['p50Ms']:.1f}`ms, head p50 `{yolo['timings']['classifierInferenceMs']['p50Ms']:.3f}`ms로 비용은 앞단이 지배합니다.

이 실행기의 런타임은 약27MB라 MobileNet FP16의 모델3.34MB가 전체 다운로드3.34MB를 뜻하지 않습니다. 같은 런타임을 캐시·재사용할 수 있으나 브라우저 저장 삭제/캐시 정책을 구현·측정한 제품이 아닙니다. [WASM 전용 runtime/번들 조정](https://onnxruntime.ai/docs/tutorials/web/deploy.html)은 추가로 배포량을 줄일 수 있는 후속 선택이며 현재 파일 합계에 반영하지 않았습니다. Python·PyTorch·원본 학습 체크포인트나 여러 후보 전체를 학생 웹앱에 배포할 필요는 없습니다.

{additional_text}

## 메모리: 확보한 것과 확보하지 못한 것

아래는 Chrome `measureUserAgentSpecificMemory()`의 페이지와 연결 Worker 추정값입니다. 준비·실행·해제 경계에서 시도한 값으로, **OS 전체 process RAM, 모델 단독 RAM, GPU VRAM, peak 메모리, 태블릿 최소 RAM이 아닙니다**. 15초timeout과 미확보는 원문에 유지했습니다. JS heap 힌트는 이 값과도 다른 지표입니다.

{memory_table}

FP16 MobileNet은 준비 후와 실행 후 추정이 크게 다릅니다. 메모리 측정 시점·브라우저 회수/arena 등 때문에 파일 크기에 비례한 고정 RAM이라고 해석하지 않습니다. 해제 API와 Worker terminate는 완료했지만 해제 후 메모리 반환량은 timeout 등으로 확정하지 못했습니다. 별도 fresh native CPU process RSS/속도도 보존했으나 브라우저/태블릿 값으로 대체하지 않았습니다. [native 프로파일 기록](../../.local/vision-classifiers-v1/training/handover.json).

## 무료 공개 후보 조건과 보류

CNN 두 가중치 및 timm은 Apache-2.0, TinyCLIP 코드·원저자와 변환 모델은 MIT 표기를 공식 출처에서 확인했습니다. 재배포 시 해당 저작권·라이선스·NOTICE/변경 표시 조건을 유지해야 합니다. 이번 로컬 추론에는 외부 모델 API 호출료가 없으며, 제품 배포 트래픽·저장·학습 비용까지 무료라고 뜻하지 않습니다. [MobileNet 모델 카드](https://huggingface.co/timm/mobilenetv3_small_100.lamb_in1k), [EfficientNet 모델 카드](https://huggingface.co/timm/efficientnet_b0.ra_in1k), [TinyCLIP 원저자 모델 카드](https://huggingface.co/wkcn/TinyCLIP-ViT-8M-16-Text-3M-YFCC15M), [TinyCLIP 코드 LICENSE](https://github.com/microsoft/Cream/blob/main/TinyCLIP/LICENSE).

YOLO는 AGPL 조건을 유지하는 무료 경로입니다. 폐쇄형 배포에서도 조건 없이 무료라는 추천을 하지 않았습니다. 새 head를 붙여도 앞단 이용 조건은 유지됩니다. 이번에는 무료 연구 비교로만 사용했습니다. [Ultralytics 라이선스](https://www.ultralytics.com/license).

| 후보 | 결정 | 근거/미측정 |
| --- | --- | --- |
| EfficientNet-B0 + MLP | 실제 카메라 데이터 추가 학습의1차 후보 | 합성4축과 기존 전화 판독 유망; 읽기 오탐·태블릿 성능은 남음 |
| MobileNetV3-Small + MLP | 저자원·최소 용량 기준으로 유지 | FP16 3.34MB와 낮은 연산; 현재 머리/전화 실패로 운영 채택 불가 |
| TinyCLIP 고정 문구 | 무학습 예비 비교로 유지 | MIT·문구 교체 가능; 전화 양성 누락,33MB 대비 이익 제한 |
| TinyCLIP + MLP | 현재 구성 우선순위 낮춤 | 추가 학습이 기존 사용자 사진의 다수라벨 기준을 넘지 못함 |
| YOLO det·pose + MLP | 좌표 설명이 필요한 별도 연구에 유지 | 읽기1/4, 앞단 비용, AGPL 조건; 현재 서비스 주력 추천 제외 |
| OpenCLIP 자체 RN50 cc12m/yfcc15m | MIT 예비 조사 후보 | visual 원본153.52MB로 더 큼; 이번 다운로드/실행 미수행 |
| MobileCLIP | 현재 제품 후보 제외 | 공식 모델 이용 약정의 제품 개발·상업 이용 제한; 실행 미수행 |
| 원저자 OpenAI CLIP | 이용 조건 근거 확인 전 보류 | 코드 MIT와 별도 가중치 이용 허락을 혼동하지 않음; 실행 미수행 |
| SigLIP2 base / EfficientNet-Lite0 / YOLO-cls | 후순위 조사 | 각각 용량·특정 가중치 조건·AGPL 및 새 head 필요; 실행 미수행 |

각 후보의 코드·가중치 조건, pinned revision과 공식 근거46개는 [조사 보고](../../.local/vision-classifiers-v1/research/research.md), [기계 판독 목록](../../.local/vision-classifiers-v1/research/candidates.json)에 있습니다. MobileCLIP 현재 이용 조건은 [공식 LICENSE_MODELS](https://github.com/apple-aiml-research/ml-mobileclip/blob/main/LICENSE_MODELS), OpenCLIP 자체 가중치 MIT는 [저자 답변](https://github.com/mlfoundations/open_clip/issues/177)으로 확인했습니다.

## 실제 태블릿에서 적용하는 방법

제품 적용 방향은 웹앱이 모델 파일과 JS/WASM 런타임을 먼저 다운로드/캐시하고 Worker에서 카메라 사진을 전처리·분류하는 것입니다. 이미지나 좌표 입력은 브라우저 메모리에 있고 CPU 연산은 학생 태블릿의 자원을 씁니다. 현재 연구 실행기는 저장된 사진 파일로만 시험했고 실제 카메라 수집·업로드 제품 기능은 구현하지 않았습니다. WebGPU를 명시적으로 실행한 별도 결과가 있을 때만 해당 GPU 경로의 근거로 사용합니다. 이번 본 비교의 필수 경로는 WASM CPU입니다.

[ORT Web 공식 지원표](https://onnxruntime.ai/docs/get-started/with-javascript/web.html)는 Chrome Android/Safari iOS의 WASM 경로를 안내합니다. 이것이 특정학생 iPad/Android에서 우리 export가 빠르고 안정적으로 돈다는 입증은 아닙니다. OS·브라우저·기기 사양·가속 operator를 실제로 확인해야 합니다. 물리 태블릿의 지연/배터리/발열, 다른 학습 화면과의 메모리 경쟁은 **모든 후보 미측정**입니다.

다음 제품 실험은 실제 tablet-camera 사진을 학생/좌석/세션별로 나누어 학습·검증·평가하고, 전화 없이 내려보기·책만 놓인 자리·책을 세워 읽기·엎드리기·가림·좌석 비움 등의 양성/음성 사례를 확보합니다. validation만으로 보류/threshold를 정하고 별도 미노출 사람 holdout으로 오탐·누락을 재평가해야 합니다. 학습은 개발 환경에서 하며 학생 기기는 export 추론만 수행하는 방향입니다.

태블릿에서는 동일 파일로 WASM smoke → 첫 적재/캐시 후 적재 → 각축 판독·추론/전체 지연 → 실제 분석 주기의 지속 부하·발열/배터리 → 탭/화면 잠금·복귀 → 학습 화면 동시 사용을 확인합니다. 필요한 모델만 한 번에 로드하고 실패/지원 불가를 정상 행동으로 합치지 않습니다. 특정 최소 RAM이나 n초 주기는 이번 데이터로 확정하지 않습니다.

## 재현과 원문 근거

```sh
# 기존 단일 실행기가 실행 중이면 같은 포트에 다시 띄우지 않습니다.
VISION_CLASSIFIER_MODEL_MANIFEST="$PWD/.local/vision-classifiers-v1/combined-export/manifest.json" \\
  node experiments/web-vision-classifiers/serve.mjs
# http://127.0.0.1:3003 : 분류 모드·WASM·evaluation 및 external 두 종류(3split)·반복3
.local/vision-classifiers-v1/env/bin/python experiments/web-vision-classifiers/integration/analyze.py \\
  --run-list .local/vision-classifiers-v1/analysis/run-list.json
```

새 train 재현은 [CNN 코드 안내](../../experiments/web-vision-classifiers/python/README.md), [TinyCLIP 안내](../../experiments/web-vision-classifiers/clip/README.md), [YOLO 특징 head 안내](../../experiments/web-vision-classifiers/features-training/README.md)를 따릅니다. 기존 봉인 프로토콜·원문은 덮어쓰지 않으며 재학습/문구 튜닝은 새 연구 버전에서 진행합니다. 저장소 밖의 기기에서는 Python 실행 없이 모델과 웹 runtime만 필요하지만 현재 연구 서버의 이미지는 로컬 host에 있으므로 별도 승인된 테스트 배포나 네트워크 연결 구성이 필요합니다. 외부 공개 서버를 이번에 배포하지 않았습니다.

{raw}

| 증거 | 원문 |
| --- | --- |
| 고정 데이터92개/라벨/crop | [manifest](../../.local/vision-classifiers-v1/dataset/manifest.json), [seal](../../.local/vision-classifiers-v1/dataset/seal.json) |
| CNN 학습·4head선택·precision/수치 | [handover](../../.local/vision-classifiers-v1/training/handover.json) |
| TinyCLIP 문구·head 선택·원graph 정합성 | [프로토콜](../../.local/vision-classifiers-v1/clip/frozen-protocol.json), [결과](../../.local/vision-classifiers-v1/clip/result.json) |
| YOLO head·사전 특징 추출 예외 | [학습 결과](../../.local/vision-classifiers-v1/web-runner/features-training/training-result.json), [원문 보존 정정 receipt](../../.local/vision-classifiers-v1/web-runner/features-training/handover-provenance-clarification.json) |
| 통합7모델 파일/SHA | [manifest](../../.local/vision-classifiers-v1/combined-export/manifest.json) |
| 첫 반복품질·전체84회 지연 재계산 | [summary](../../.local/vision-classifiers-v1/analysis/summary.json), [run-list](../../.local/vision-classifiers-v1/analysis/run-list.json) |
| 독립 verifier/reviewer | [검증 폴더](../../.local/vision-classifiers-v1/verification/), [리뷰 폴더](../../.local/vision-classifiers-v1/review/) |

네이티브와 웹의 입력·판정 정합성은 다음과 같습니다. FP16 수치 차이를 완전 동일한 계산으로 부르지 않으며, 동일 tensor여도 backend/precision에 따른 logit 차이가 있습니다.

{parity}

데이터 manifest SHA `{data['datasetManifest']['sha256']}`; 통합 모델 manifest SHA `{data['combinedModelManifest']['sha256']}`; 웹 source aggregate SHA `{data['frozenBrowserSource']}`; 프로토콜 SHA `{protocol_digest}`. Git은 unborn HEAD/base 없음이며 현재 미커밋 source의 내용 해시로 식별합니다. 기존 SPEC-001/002·원본 결과·제품 프론트/백엔드·공유 TODO는 유지했습니다. 커밋·푸시·PR·배포를 하지 않았습니다.

## 절차 편차와 해석 제한

CNN의 train/validation 계산·고정 encoder와 threshold는 독립 재계산으로 확인했습니다. 다만 각 head의 heldout 진단을 먼저 계산하고 validation-loss 기반 최종 head 선택 artifact를 마지막에 기록했습니다. **모든 최종 선택 artifact가 평가 전에 시간상 봉인됐다는 증거는 없습니다.** 선택 코드가 heldout 점수를 참조하지 않음을 확인했으며 이 편차를 숨기기 위한 재봉인/과거 산출물 덮어쓰기를 하지 않았습니다. TinyCLIP learned head는 최종 선택 artifact 후 heldout 행동logits를 계산했지만, 라벨을 쓰지 않는 heldout 이미지 embedding 추출은 선택 전에 수행했습니다.

첫 YOLO78 실제 추출 원문은 source_changed_during_run을 유지합니다. 시작8584909…와 종료39795… snapshot 직접diff에서 변경은 adapter.test.mjs 하나이고 common 및 실제feature 실행6경로 bytes는 모두 동일합니다. strict guard와 exact복원 proof를 확인한 학습 입력 preflight로만 사용했습니다. generic guard/note는 가능한 더넓은 이미지validation 예외를 설명한 부분이 있으나 실제적용delta와 구분하는 추가receipt를 남겼습니다. 실제 학습 당시 trainer SHA 7a2d2061… snapshot을 보존했습니다. 이후 종료 snapshot 우선 참조를 보완한 현재 guard 코드와 실제 학습 당시 소스를 구분하며 fit·threshold·metric 로직은 바꾸지 않았습니다. 최종 YOLO+head는 이번 동결454e… source의 새 실제 Chrome 배치이며 최초추출 성능을 합치지 않았습니다.

이 보고서는 공개 모델을 실제 준비·학습·웹 시험해 다음 후보를 제시하는 연구 결과입니다. 합성80개/외부12개로 운영 정확도, 집중도·학업 성과, 실제학생 태블릿 최소 사양을 입증하지 않았습니다. 기존 큰 VLM의 소수사진 결과와 이번 학습 CNN의 조건이 달라 하나의 통계적 성능 순위로 합산하지 않습니다. [기존3후보](web-vision-results.md), [기존추가2후보](web-vision-candidates-results.md)는 별도 원문입니다.
'''
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(text, encoding="utf-8")
    print(f"REPORT {args.output} bytes={args.output.stat().st_size} sha256={hashlib.sha256(args.output.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    main()
