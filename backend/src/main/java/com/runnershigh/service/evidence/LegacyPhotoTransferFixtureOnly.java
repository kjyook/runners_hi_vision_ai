package com.runnershigh.service.evidence;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;

/** Retired binary transfer. Its opt-in configuration is usable only on the test classpath. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ConditionalOnClass(name = "com.runnershigh.service.evidence.LegacyPhotoTransferFixture")
public @interface LegacyPhotoTransferFixtureOnly {}
