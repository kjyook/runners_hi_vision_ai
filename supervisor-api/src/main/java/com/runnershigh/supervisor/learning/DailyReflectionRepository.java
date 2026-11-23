package com.runnershigh.supervisor.learning;

import org.springframework.data.jpa.repository.JpaRepository;

public interface DailyReflectionRepository extends JpaRepository<DailyReflection, DailyReflection.Key> {
}
