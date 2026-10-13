# TinyCLIP의 로컬 행동 관찰 연구

제품 기능과 분리한 연구입니다. 모델·사진·학습 결과는 `.local/vision-classifiers-v1/clip/`에만 보존합니다. 원저자 모델과 변환 모델 카드의 MIT 표기, revision, 다운로드 기대/실제 SHA를 함께 기록합니다.

## 두 방식

- **고정 문구 비교**: TinyCLIP의 텍스트 모델로 네 축의 yes/no 문구 각각 두 개를 로컬에서 한 번 인코딩합니다. 원래 logit scale과 class별 평균 차이를 512×4 투영 행렬에 담습니다. 브라우저에는 이미지 모델과 이 행렬만 배포하며, 텍스트 모델·tokenizer가 실행되거나 사진이 외부로 전송되지 않습니다. 문구·0.5 threshold는 이미지 추론 전에 `frozen-protocol.json`에 저장합니다. sigmoid는 상대 문구 유사도이며 검증된 행동 확률이 아닙니다.
- **학습 head**: 같은 고정 이미지 모델의 512개 숫자 특징에 선형/128 hidden MLP를 학습하고 validation loss로 고릅니다. 입력은 원본 사진이며, 몸 관절 좌표를 입력받는 YOLO 분류기와는 다릅니다. train만 네 augmentation으로 확장하고 feature 정규화도 train만 사용합니다. checkpoint·threshold 선택은 validation만 참조하고, 최종 선택 파일 저장 뒤 heldout 행동 출력/점수를 계산합니다.

두 방식 모두 카메라 전체 구도를 보존하는 224 letterbox/pad114와 CLIP 채널 normalize를 사용합니다. 사전 학습 원래 전처리의 center-crop/bicubic과 다르며, 평가 결과에 따라 이를 바꾸지 않습니다.

## 재현

기본 환경은 `../python/README.md`의 격리 환경이며 추가 패키지는 `tokenizers==0.23.3`입니다. 부모가 `.local/vision-classifiers-v1/clip/fetch_tinyclip.py`로 공개 pinned 변환 그래프와 tokenizer를 내려받고 receipt를 보존한 뒤 실행했습니다.

```sh
.local/vision-classifiers-v1/env/bin/python experiments/web-vision-classifiers/clip/prepare.py
```

이미 freeze 파일이 있으면 덮어쓰기를 거부합니다. 재학습은 새 연구 버전/별도 root의 데이터로 진행해야 합니다. `result.json`, 두 `*-reference.json`, 원본/vision-only graph 원문, text embedding matrix, head checkpoint, train/validation 선택 이력과 환경을 보존합니다. native 전체 92개에서 graph를 합치기 전 수치와 비교합니다. native 성공과 실제 브라우저 호환성은 별도입니다.

웹 실행은 부모의 `../integration/prepare.py`가 선택 결과를 복사한 `combined-export/manifest.json`을 사용합니다. 모델 파일은 각각 약33MB이며 실제 bytes/SHA는 manifest가 원본입니다. 파일 크기는 브라우저 RAM 또는 실제 태블릿 최소 RAM을 뜻하지 않습니다.

## 공식 근거

- [원저자 TinyCLIP 모델](https://huggingface.co/wkcn/TinyCLIP-ViT-8M-16-Text-3M-YFCC15M)
- [pinned ONNX 변환](https://huggingface.co/onnx-community/TinyCLIP-ViT-8M-16-Text-3M-YFCC15M-ONNX/tree/9463a9c508a344c837ffefe9d724f3827bf2dc79)
- [원저자 코드](https://github.com/microsoft/Cream/tree/main/TinyCLIP)

표본이 작고 합성 데이터로 학습했으며 실제 학생 태블릿·현장 운영 사진·배터리/발열은 검증하지 않았습니다. 집중도나 학습 성과를 판단하는 모델로 해석하지 않습니다.
