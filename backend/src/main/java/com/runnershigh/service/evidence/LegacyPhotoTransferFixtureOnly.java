package com.runnershigh.service.evidence;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import com.runnershigh.service.shared.LegacyStorageFixtureOnly;

/** Retired binary transfer. Its opt-in configuration is usable only on the test classpath. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@LegacyStorageFixtureOnly
public @interface LegacyPhotoTransferFixtureOnly {}
