package com.runnershigh.service.shared;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/** The old storage protocol can run only in an explicitly pinned regression fixture. */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@ConditionalOnClass(name = "com.runnershigh.service.evidence.LegacyPhotoTransferFixture")
@ConditionalOnProperty(name = "spring.flyway.target", havingValue = "44")
public @interface LegacyStorageFixtureOnly {}
