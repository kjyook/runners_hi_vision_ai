package com.runnershigh.service.supervision.engine;

import static com.runnershigh.service.supervision.engine.Frames.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class EvidenceSelectorTest {

    private static EpisodeState episode(String startRef, String confirmRef) {
        return new EpisodeState(Behavior.PHONE_USAGE, T0, "f-0", startRef, T0.plusSeconds(200), 0,
                T0.plusSeconds(180), "f-180", confirmRef);
    }

    private static List<FrameRef> frames(long from, long to) {
        List<FrameRef> list = new ArrayList<>();
        for (long s = from; s <= to; s += 20) {
            list.add(new FrameRef("f-" + s, T0.plusSeconds(s), "img-" + s));
        }
        return list;
    }

    @Test
    void 시작_중간_확정_3장() {
        List<EvidencePick> picks = EvidenceSelector.select(episode("img-0", "img-180"), frames(0, 180));
        assertEquals(3, picks.size());
        assertEquals(EvidenceType.START, picks.get(0).type());
        assertEquals("img-0", picks.get(0).evidenceRef());
        assertEquals(EvidenceType.MIDDLE, picks.get(1).type());
        assertEquals("img-80", picks.get(1).evidenceRef(), "중간 90초에 가장 가까운 프레임(동률이면 이른 쪽)");
        assertEquals(EvidenceType.CONFIRMATION, picks.get(2).type());
        assertEquals("img-180", picks.get(2).evidenceRef());
    }

    @Test
    void 이미지_참조가_없으면_있는_것만() {
        List<FrameRef> noImages = new ArrayList<>();
        for (long s = 20; s < 180; s += 20) {
            noImages.add(new FrameRef("f-" + s, T0.plusSeconds(s), null));
        }
        List<EvidencePick> picks = EvidenceSelector.select(episode(null, "img-180"), noImages);
        assertEquals(1, picks.size());
        assertEquals(EvidenceType.CONFIRMATION, picks.get(0).type());

        assertEquals(0, EvidenceSelector.select(episode(null, null), List.of()).size());
    }

    @Test
    void 같은_이미지는_한번만() {
        List<FrameRef> same = List.of(new FrameRef("f-40", T0.plusSeconds(40), "img-same"));
        List<EvidencePick> picks = EvidenceSelector.select(episode("img-same", "img-same"), same);
        assertEquals(1, picks.size());
        assertEquals(EvidenceType.START, picks.get(0).type());
    }
}
