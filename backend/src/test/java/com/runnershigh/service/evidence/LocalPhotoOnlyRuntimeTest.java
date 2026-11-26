package com.runnershigh.service.evidence;

import com.runnershigh.service.observations.IntervalEvidenceLineageReader;
import com.runnershigh.service.observations.ObservationIntakeController;
import com.runnershigh.service.observations.ObservationIntakeService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.web.servlet.config.annotation.DelegatingWebMvcConfiguration;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import static org.assertj.core.api.Assertions.assertThat;

class LocalPhotoOnlyRuntimeTest {
    @Test
    void packagedRuntimeDoesNotExposePhotoRoutesEvenWithOldSettings() {
        new WebApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader(LegacyPhotoTransferFixture.class))
                .withPropertyValues("rhv.evidence.enabled=true", "rhv.interval-evidence.enabled=true", "spring.flyway.target=44")
                .withUserConfiguration(DelegatingWebMvcConfiguration.class,
                        StudentEvidenceConfiguration.class, IntervalEvidenceConfiguration.class,
                        StudentEvidenceController.class, IntervalEvidenceController.class,
                        TeacherEvidenceReadController.class, TeacherIntervalEvidenceController.class,
                        ReportIntervalEvidenceController.class, TeacherEvidenceReadService.class,
                        TeacherIntervalEvidenceReadService.class, ReportIntervalEvidenceReadService.class,
                        IntervalEvidenceLineageReader.class, IntervalEvidenceErrors.class,
                        ObservationIntakeController.class, ObservationIntakeService.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(EvidenceBlobStore.class)
                            .doesNotHaveBean(StudentEvidenceController.class)
                            .doesNotHaveBean(IntervalEvidenceController.class)
                            .doesNotHaveBean(TeacherEvidenceReadController.class)
                            .doesNotHaveBean(TeacherIntervalEvidenceController.class)
                            .doesNotHaveBean(ReportIntervalEvidenceController.class)
                            .doesNotHaveBean(ObservationIntakeController.class)
                            .doesNotHaveBean(ObservationIntakeService.class);
                    var mappings = context.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
                    assertThat(mappings.getHandlerMethods().keySet()).noneMatch(mapping ->
                            mapping.getPatternValues().stream().anyMatch(path -> path.contains("evidence")));
                });
    }
}
