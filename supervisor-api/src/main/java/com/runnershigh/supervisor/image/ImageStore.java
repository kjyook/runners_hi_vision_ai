package com.runnershigh.supervisor.image;

import java.util.Optional;

/**
 * 캡처 이미지 원본 저장소. DB 에는 참조값(imageRef)과 메타데이터만 둔다.
 * 실제 저장소(기존 학생 시스템·객체 저장소 등)가 정해지면 이 인터페이스의 구현을 추가한다.
 */
public interface ImageStore {

    Optional<StoredImage> load(String imageRef);

    /** 저장을 지원하는지(none 구현은 false) */
    boolean writable();

    /** imageRef 로 원본을 저장한다. writable()=false 면 호출하지 않는다. */
    void save(String imageRef, byte[] bytes, String contentType);
}
