import { Suspense } from "react";
import { StudyView } from "./study-view";

export default function Page() {
  // useSearchParams(계획 미리 고르기)를 쓰므로 Suspense 경계가 필요하다
  return <Suspense fallback={null}><StudyView /></Suspense>;
}
