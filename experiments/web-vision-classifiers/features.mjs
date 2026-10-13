// Input features only. This module never derives behavioral labels.
export const FEATURE_VERSION = 'yolo26-det-pose-features-78-v1';
const JOINTS = ['nose', 'left_eye', 'right_eye', 'left_ear', 'right_ear', 'left_shoulder', 'right_shoulder',
  'left_elbow', 'right_elbow', 'left_wrist', 'right_wrist', 'left_hip', 'right_hip', 'left_knee', 'right_knee', 'left_ankle', 'right_ankle'];
const OBJECT_FIELDS = ['present', 'x1', 'y1', 'x2', 'y2', 'score', 'left_wrist_distance', 'right_wrist_distance', 'both_wrists_valid'];
export const FEATURE_NAMES = Object.freeze([
  ...JOINTS.flatMap(name => [`pose_${name}_x`, `pose_${name}_y`, `pose_${name}_confidence`]),
  'person_x1', 'person_y1', 'person_x2', 'person_y2', 'person_score',
  ...['phone', 'book'].flatMap(name => OBJECT_FIELDS.map(field => `${name}_${field}`)),
  'pose_present', 'person_count_capped_10', 'phone_count_capped_10', 'book_count_capped_10',
]);
export const FEATURE_SCHEMA = Object.freeze({ version: FEATURE_VERSION, length: 78, names: FEATURE_NAMES,
  normalization: 'x/width,y/height; wrist distance/image diagonal; counts min(n,10)/10',
  selection: 'largest-area pose, then largest-area detector person; phone/book highest confidence; ties sourceIndex ascending',
  keypointMinConfidence: 0.25, missingKeypoint: 'x=y=0,confidence preserved (or zero if absent)',
  missingObject: 'all nine values zero; present=0', missingWristDistance: 1,
  coordinateSpace: 'original_image_pixels', interpretation: 'Numeric features only; no behavioral rules or observations' });
const clip = value => Math.max(0, Math.min(1, Number.isFinite(value) ? value : 0));
const area = item => Math.max(0, item.bbox[2] - item.bbox[0]) * Math.max(0, item.bbox[3] - item.bbox[1]);
const largest = instances => [...instances].sort((a, b) => area(b) - area(a) || b.score - a.score || (a.sourceIndex ?? 0) - (b.sourceIndex ?? 0))[0];
const strongest = instances => [...instances].sort((a, b) => b.score - a.score || (a.sourceIndex ?? 0) - (b.sourceIndex ?? 0))[0];
export function extractFeatures({ detections, poses, width, height }) {
  if (!Number.isFinite(width) || !Number.isFinite(height) || width <= 0 || height <= 0) throw new Error('Invalid feature geometry');
  const people = detections.filter(item => item.classId === 0), phones = detections.filter(item => item.classId === 67), books = detections.filter(item => item.classId === 73);
  const pose = largest(poses), person = pose ?? largest(people);
  const points = new Map((pose?.keypoints ?? []).map(point => [point.name, point]));
  const valid = point => Boolean(point && Number.isFinite(point.x) && Number.isFinite(point.y)
    && point.confidence >= FEATURE_SCHEMA.keypointMinConfidence && point.withinImage !== false);
  const vector = [];
  for (const name of JOINTS) {
    const point = points.get(name);
    vector.push(valid(point) ? clip(point.x / width) : 0, valid(point) ? clip(point.y / height) : 0, clip(point?.confidence));
  }
  const normalizedBox = item => item ? [clip(item.bbox[0] / width), clip(item.bbox[1] / height), clip(item.bbox[2] / width), clip(item.bbox[3] / height)] : [0, 0, 0, 0];
  vector.push(...normalizedBox(person), clip(person?.score));
  const object = instances => {
    const item = strongest(instances); if (!item) return Array(9).fill(0);
    const left = points.get('left_wrist'), right = points.get('right_wrist');
    const cx = (item.bbox[0] + item.bbox[2]) / 2, cy = (item.bbox[1] + item.bbox[3]) / 2;
    const distance = wrist => valid(wrist) ? clip(Math.hypot(wrist.x - cx, wrist.y - cy) / Math.hypot(width, height)) : 1;
    return [1, ...normalizedBox(item), clip(item.score), distance(left), distance(right), valid(left) && valid(right) ? 1 : 0];
  };
  vector.push(...object(phones), ...object(books), pose ? 1 : 0, Math.min(people.length, 10) / 10, Math.min(phones.length, 10) / 10, Math.min(books.length, 10) / 10);
  if (vector.length !== FEATURE_SCHEMA.length || vector.some(value => !Number.isFinite(value))) throw new Error('Feature shape/finite invariant failed');
  return { featureVersion: FEATURE_VERSION, features: vector, selected: {
    poseSourceIndex: pose?.sourceIndex ?? null, personSourceIndex: person?.sourceIndex ?? null,
    phoneSourceIndex: strongest(phones)?.sourceIndex ?? null, bookSourceIndex: strongest(books)?.sourceIndex ?? null,
    poseCount: poses.length, personCount: people.length, phoneCount: phones.length, bookCount: books.length,
  } };
}
