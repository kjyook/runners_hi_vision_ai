package com.runnershigh.supervisor.learning;

/** 학생 학습 내비게이션 코드값(SPEC-016). DB 에는 이름 문자열로 저장한다. */
public final class LearningEnums {

    private LearningEnums() {
    }

    public enum PlanStatus { PLANNED, IN_PROGRESS, DONE, SKIPPED }

    /** 목표 단위: 문제·쪽·단어·지문·단원·강·분·개 */
    public enum PlanUnit { PROBLEM, PAGE, WORD, PASSAGE, CHAPTER, LECTURE, MINUTE, ITEM }

    public enum SessionType { SELF_STUDY, CLASS }

    public enum SessionEndReason { USER, REPLACED }

    public enum BreakSource { MANUAL, SUGGESTED }
}
