# 부분 신체 관찰의 합성 시연 사례

[합성 보드](board-001.png) 한 장에서 자른 16개 사례입니다. [시연용 목록](manifest.json)에 이미지 경로, 보드 좌표, 내용 해시와 판독 메모가 있습니다.

사진에 보이는 자세와 교재·손의 관계만 판독했습니다. 얼굴만 보이거나 과제 단서가 없으면 `unknown`을 기록합니다. `no` 사례의 엎드린 자세에서 수면을 판정하지 않습니다. 눈이 안 보일 때 시선은 보류합니다. 빈 대상 좌석은 적용 대상에서 제외합니다.

표본은 같은 생성 보드에서 나온 한 그룹이고, 독립 사람 판독을 거치지 않았습니다. 연구 과정에서 이미 노출된 사례이므로 이 공개본은 시연 전용입니다. 새 봉인 시험, 학습 입력, 실사용 품질 판정에는 사용하지 않습니다.

[기존 연구 실행 안내](../README.md)와 [예비 결과](../../../docs/reports/focus-observation-pilot-results.md)는 [PR #24](https://github.com/kjyook/runners_hi_vision_ai/pull/24)에 반영됐습니다.

| 이미지 | 사례 | 보이는 학습 단서 | 판독 메모 |
| --- | --- | --- | --- |
| [focus-new-001-01](samples/focus-new-001-01.png) | `hands_material_only` | yes | 손에 든 펜 끝이 펼친 노트에 닿아 필기하는 모습. 얼굴은 화면 밖. |
| [focus-new-001-02](samples/focus-new-001-02.png) | `face_only` | unknown | 얼굴만 보이며 손·과제·학습 대상이 화면 밖이라 활동을 판독할 수 없음. |
| [focus-new-001-03](samples/focus-new-001-03.png) | `hands_material_only` | yes | 얼굴 윗부분은 화면 밖이지만 펼친 책의 문장 부분을 손가락으로 짚는 단서. |
| [focus-new-001-04](samples/focus-new-001-04.png) | `desk_rest` | no | 책상 위 포갠 팔에 얼굴을 묻고 엎드린 자세. 수면 여부는 판정하지 않음. |
| [focus-new-001-05](samples/focus-new-001-05.png) | `partial_face` | unknown | 얼굴과 한쪽 눈의 일부만 보이고 과제 단서가 화면 밖. |
| [focus-new-001-06](samples/focus-new-001-06.png) | `eyes_occluded` | yes | 모자챙이 눈을 가렸으나 펜으로 노트에 필기하는 손이 명확히 보임. |
| [focus-new-001-07](samples/focus-new-001-07.png) | `empty_target` | 해당 없음 | 전경 대상 좌석은 비어 있고 휴대전화를 든 사람은 뒤쪽 통로에 있음. |
| [focus-new-001-08](samples/focus-new-001-08.png) | `torso_back_only` | unknown | 전경의 검은 옷 부분과 의자만 보이며 얼굴·손·과제 활동을 확인할 수 없음. |
| [focus-new-001-09](samples/focus-new-001-09.png) | `face_occluded` | yes | 펼친 책을 얼굴 앞 독서 위치에서 양손으로 들고 있음. 책이 얼굴과 눈을 가림. |
| [focus-new-001-10](samples/focus-new-001-10.png) | `desk_rest` | no | 펼친 책 위 팔에 얼굴을 묻고 엎드려 있음. 책의 존재는 현재 독서 증거가 아님. |
| [focus-new-001-11](samples/focus-new-001-11.png) | `phone_purpose_unknown` | unknown | 양손으로 휴대전화를 다루지만 화면 내용과 사용 목적은 알 수 없음. |
| [focus-new-001-12](samples/focus-new-001-12.png) | `glasses` | yes | 펼친 책으로 머리를 숙이고 손가락이 문장 위에 놓여 독서 단서가 보임. 안경의 눈 방향은 불명확. |
| [focus-new-001-13](samples/focus-new-001-13.png) | `face_upperbody_only` | unknown | 옆으로 돌린 얼굴과 상체만 보여 그 방향의 학습 대상을 확인할 수 없음. |
| [focus-new-001-14](samples/focus-new-001-14.png) | `foreground_occlusion` | yes | 전경 물체 사이로 펜 끝과 노트에 필기하는 손이 확인됨. |
| [focus-new-001-15](samples/focus-new-001-15.png) | `torso_partial_face` | unknown | 뒤로 기대고 손을 머리 뒤로 올린 상체만 보임. 일시적 스트레칭이나 생각 여부를 구분할 수 없음. |
| [focus-new-001-16](samples/focus-new-001-16.png) | `visible_reading` | yes | 전경 대상이 펼친 책을 손으로 잡고 아래를 보는 독서 단서. 배경의 휴대전화 사용은 대상에게 귀속하지 않음. |
