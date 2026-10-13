# v5 제한 학습 실험

채택 원본은 `.local/vision-classifiers-v5/planning/adopted-protocol-v2.md`다. 고정 EfficientNet-B0+MLP128에서 R0/R1 무학습 대조군, head8개, tail2개를 새 validation48만으로 비교한다. head/phone 우선 순위와 pooled recall/spec 조건을 사용하며 view hard gate는 추가하지 않는다.

`fit.py`는 train256/새 validation48 manifest만 받는다. 기존 train160의 image/label identity를 비교하고 기존 validation/진단 식별값과 예정 test 가족을 차단한다. seal에는 v4와 같은 protocolPath/protocolSha256/manifestPath/manifestSha256/sourceManifests 외에 라벨 없는 `excludedIdentities`와 신규 test6의 `forbiddenGroupIds`가 필요하다. 신규 sample의 `viewCategory`는 front/offset/scale 중 하나다. dataset preflight와 source freeze의 SHA도 고정한다.

기존 캐시에서 train640행만 검증해 가져오고 새96×4+validation48을 추출한다. 원본 validation 캐시 행은 읽지 않는다. 모든 재사용 행의 실제 전처리 tensor SHA를 대조하고 대표 full path parity를 수행한다. 새로운 train1024행의 mean/std를 모든 학습 후보에 고정한다. H3는 loss 입력만512행이다.

균형손실은 축마다 positive-known BCE와 negative-known BCE의 평균에 각각0.5를 준 뒤 네 축을 평균한다. train 전체 support에서 고정한 계수를 사용하므로 tail minibatch에서 class weight를 재계산하지 않는다. unknown은 gradient와 class support에서 제외한다. 모든 후보의 checkpoint 기준은 새 validation 균형 BCE다.

단위 검증:

fixture tensor와 작은 Linear 모델의 임시 step만 사용한다. 시간 제한이 epoch 중간에 걸려도 마지막 완료 checkpoint를 복원하는 경계까지 포함하며 실제 EfficientNet 학습이나 새 validation 추론은 실행하지 않는다.

```sh
.local/vision-classifiers-v1/env/bin/python -B experiments/web-vision-classifiers-v5/training/test_contract.py
```

부모의 실제 fit GO 이후 실행한다. 아래 SHA/경로 인자는 부모가 봉인한 실제값으로 채운다. fit 출력 폴더는 v5 training 아래 새 경로여야 하며 기존 결과를 덮어쓰지 않는다.

```sh
.local/vision-classifiers-v1/env/bin/python -B experiments/web-vision-classifiers-v5/training/fit.py \
  --manifest MANIFEST --expected-manifest-sha SHA \
  --trainval-seal SEAL --expected-seal-sha SHA \
  --dataset-preflight PREFLIGHT --expected-preflight-sha SHA \
  --source-freeze SOURCE_FREEZE --output .local/vision-classifiers-v5/training/run1
```

raw epoch JSONL, optimizer/loss 계수, seed 초기값, gradient·BN 불변, 시간·전체 Python 메모리, checkpoint/ONNX와 validation 입력/logit을 기록한다. 같은 가중치는 validation 연산을 공유할 수 있으며 참조 모델과 실제 forward 수를 따로 남긴다. 모든 후보와 선정 JSON·threshold·source·data를 봉인한 뒤 종료한다. test 평가기는 별도 GO 이후 새 파일로 준비하며 기존 fit source와 선정 결과를 고치지 않는다.
