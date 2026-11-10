package com.runnershigh.supervisor.image;

import java.time.Instant;
import java.util.List;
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

    /** 원본을 지운다. 없으면 아무것도 하지 않는다(멱등). */
    void delete(String imageRef);

    /**
     * 정합성 점검용: before 이전에 저장된 원본의 참조값(최대 limit 개).
     * 목록을 제공하지 못하는 저장소는 빈 목록을 돌려준다(그 경우 고아 정리는 롤백 보상에만 의존한다).
     */
    default List<String> listStoredBefore(Instant before, int limit) {
        return List.of();
    }

    /** 저장 도중 서버가 멈춰 남은 임시 파일 중 before 이전 것을 지우고 지운 개수를 돌려준다. */
    default int purgeTempFilesBefore(Instant before) {
        return 0;
    }
}
