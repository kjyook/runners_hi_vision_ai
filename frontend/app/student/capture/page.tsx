import type { Metadata } from "next";
import StudentCapture from "../student-capture";

export const metadata: Metadata = {
  title: "학습 카메라 테스트 · 러너스 하이",
  description: "학생 기기에서 카메라 이미지를 캡처해 감독관 모니터링 서버로 보내는 화면(개발용)",
};

export default function StudentCapturePage() {
  return <StudentCapture />;
}
