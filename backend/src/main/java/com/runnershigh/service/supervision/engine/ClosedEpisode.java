package com.runnershigh.service.supervision.engine;

import java.time.Instant;

public record ClosedEpisode(EpisodeState episode, Instant endedAt, EpisodeEndReason reason) {
}
