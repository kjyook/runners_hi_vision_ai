package com.runnershigh.supervisor;

import com.runnershigh.supervisor.support.MySqlTestContainerConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
@Import(MySqlTestContainerConfig.class)
class SupervisorApiApplicationTests {

    @Test
    void contextLoads() {
    }
}
