package com.runnershigh.supervisor.image;

import java.util.Optional;

/** 저장소 미연동: 저장하지 않고 항상 "이미지 없음". 없는 이미지를 만들지 않는다. */
public class UnavailableImageStore implements ImageStore {

    @Override
    public Optional<StoredImage> load(String imageRef) {
        return Optional.empty();
    }

    @Override
    public boolean writable() {
        return false;
    }

    @Override
    public void save(String imageRef, byte[] bytes, String contentType) {
        throw new IllegalStateException("이미지 저장소가 설정되지 않았습니다");
    }

    @Override
    public void delete(String imageRef) {
        // 저장한 것이 없다
    }
}
