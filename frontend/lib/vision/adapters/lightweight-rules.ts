import { axisRecord, type VisionEvidence, type VisionObservations, type VisionReasonCodes } from "@runners-high/contracts";

export const LIGHTWEIGHT_RULES_VERSION = "pose-object-rules-v1";
export const LIGHTWEIGHT_CAPABILITIES = { person_visible: true, head_down: true, phone_interaction: true, reading_or_writing: false } as const;
export interface RuleLandmark { x: number; y: number; visibility?: number }
export interface RuleObject { name: string; score: number; box: { x: number; y: number; width: number; height: number } }
type Mutable<T> = { -readonly [Key in keyof T]: T[Key] };

/** Geometric proxies, not trained behavior classifiers or concentration measures. */
export function observeLightweight(objects: readonly RuleObject[], landmarks: readonly RuleLandmark[], width: number, height: number): { observations: VisionObservations; reasonCodes: VisionReasonCodes; evidence: VisionEvidence } {
  const observations = axisRecord("unknown") as Mutable<VisionObservations>;
  const reasonCodes: Mutable<VisionReasonCodes> = { person_visible: "person_not_detected_not_absence", head_down: "pose_evidence_insufficient", phone_interaction: "phone_hand_evidence_insufficient", reading_or_writing: "unsupported_observation" };
  const evidence = axisRecord(null) as Mutable<VisionEvidence>;
  const persons = objects.filter(item => item.name === "person" && item.score >= 0.55);
  if (persons.length) {
    observations.person_visible = "yes";
    reasonCodes.person_visible = null;
    evidence.person_visible = `person_detection_count_${persons.length}_threshold_0_55_not_behavior_confidence`;
  }
  if (persons.length !== 1) {
    if (persons.length > 1) { reasonCodes.head_down = "multiple_people_pose_ambiguous"; reasonCodes.phone_interaction = "multiple_people_phone_ambiguous"; }
    return { observations, reasonCodes, evidence };
  }
  const visible = (index: number) => {
    const point = landmarks[index];
    return point && (point.visibility ?? 0) >= 0.7 && Number.isFinite(point.x) && Number.isFinite(point.y) && point.x >= 0 && point.x <= 1 && point.y >= 0 && point.y <= 1 ? point : null;
  };
  const nose = visible(0), leftEar = visible(7), rightEar = visible(8), leftShoulder = visible(11), rightShoulder = visible(12);
  const person = persons[0]!.box;
  const inPerson = (point: RuleLandmark) => point.x * width >= person.x && point.x * width <= person.x + person.width && point.y * height >= person.y && point.y * height <= person.y + person.height;
  if (nose && leftEar && rightEar && leftShoulder && rightShoulder && [nose, leftShoulder, rightShoulder].every(inPerson)) {
    const shoulderWidth = Math.abs(leftShoulder.x - rightShoulder.x) * width;
    const earRoll = Math.abs(leftEar.y - rightEar.y) * height;
    const shoulderRoll = Math.abs(leftShoulder.y - rightShoulder.y) * height;
    if (shoulderWidth >= width * 0.08 && earRoll / shoulderWidth <= 0.25 && shoulderRoll / shoulderWidth <= 0.25) {
      const ratio = (nose.y - (leftEar.y + rightEar.y) / 2) * height / shoulderWidth;
      evidence.head_down = `nose_minus_ears_over_shoulder_width_${ratio.toFixed(3)}_geometric_proxy`;
      if (ratio >= 0.30) { observations.head_down = "yes"; reasonCodes.head_down = "head_pitch_geometry_proxy"; }
      else if (ratio <= -0.10) { observations.head_down = "no"; reasonCodes.head_down = "head_pitch_geometry_proxy"; }
      else reasonCodes.head_down = "head_pitch_ambiguous_band";
    } else reasonCodes.head_down = "head_pitch_roll_or_scale_ambiguous";
  }
  const phones = objects.filter(item => item.name === "cell phone" && item.score >= 0.55);
  const hands = [15, 16, 19, 20].map(visible).filter((point): point is RuleLandmark => point !== null && inPerson(point));
  for (const phone of phones) {
    const center = { x: (phone.box.x + phone.box.width / 2) / width, y: (phone.box.y + phone.box.height / 2) / height };
    if (!inPerson(center)) continue;
    const margin = Math.max(phone.box.width, phone.box.height) * 0.15;
    if (hands.some(hand => hand.x * width >= phone.box.x - margin && hand.x * width <= phone.box.x + phone.box.width + margin && hand.y * height >= phone.box.y - margin && hand.y * height <= phone.box.y + phone.box.height + margin)) {
      observations.phone_interaction = "yes";
      reasonCodes.phone_interaction = "phone_hand_proximity_proxy";
      evidence.phone_interaction = "detected_phone_and_visible_hand_proximity_same_person_not_phone_purpose";
      break;
    }
  }
  return { observations, reasonCodes, evidence };
}
