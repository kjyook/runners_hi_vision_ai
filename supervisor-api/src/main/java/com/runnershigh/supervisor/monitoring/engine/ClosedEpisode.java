package com.runnershigh.supervisor.monitoring.engine;

import java.time.Instant;

public record ClosedEpisode(EpisodeState episode, Instant endedAt, EpisodeEndReason reason) {
}
