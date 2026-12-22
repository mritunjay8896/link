package com.example;

import com.example.signaling.RoomModels;

import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Scenario 4: Room code integrity & cross-aspect-ratio normalized coordinate mapping.
 */
public class LinkDeskAuditTest {

    @Test
    public void roomCodeGeneratorProducesValidDiverseSixDigitCodes() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            String code = RoomModels.generateRoomCode();
            assertTrue("Expected 6-digit code: " + code, RoomModels.isValidRoomCode(code));
            int num = Integer.parseInt(code);
            assertTrue("Out of range: " + num, num >= 100000 && num <= 999999);
            seen.add(code);
        }
        assertTrue("Expected high entropy across 1000 codes", seen.size() > 990);
    }

    @Test
    public void roomCodeValidatorRejectsInvalidFormatsAndFormatsProperly() {
        assertFalse(RoomModels.isValidRoomCode(null));
        assertFalse(RoomModels.isValidRoomCode(""));
        assertFalse(RoomModels.isValidRoomCode("12345"));
        assertFalse(RoomModels.isValidRoomCode("1234567"));
        assertFalse(RoomModels.isValidRoomCode("123 456"));
        assertFalse(RoomModels.isValidRoomCode("12ab56"));
        assertTrue(RoomModels.isValidRoomCode("482915"));
        assertEquals("482 915", RoomModels.formatRoomCode("482915"));
        assertEquals("— — —", RoomModels.formatRoomCode("bad"));
    }

    @Test
    public void mapsAspectFitCoordinatesAcrossMismatchedScreens() {
        // Tall 1080x2400 host (9:20) displayed on wider 1080x1920 viewer (9:16) -> side pillarboxes
        float[] center = ViewerActivity.mapVideoCoords(540f, 960f, 1080, 1920, 1080, 2400);
        assertNotNull(center);
        assertEquals(0.5f, center[0], 0.001f);
        assertEquals(0.5f, center[1], 0.001f);

        // Touch in left black pillarbox bar must return null
        assertNull(ViewerActivity.mapVideoCoords(20f, 960f, 1080, 1920, 1080, 2400));

        // 1920x1080 landscape host displayed on 1080x2400 portrait viewer -> top/bottom letterbox bars
        float[] landscapeCenter = ViewerActivity.mapVideoCoords(540f, 1200f, 1080, 2400, 1920, 1080);
        assertNotNull(landscapeCenter);
        assertEquals(0.5f, landscapeCenter[0], 0.001f);
        assertEquals(0.5f, landscapeCenter[1], 0.001f);

        // Touch in top black letterbox bar must return null
        assertNull(ViewerActivity.mapVideoCoords(540f, 100f, 1080, 2400, 1920, 1080));

        // Zero dimensions never throw or return NaN
        assertNull(ViewerActivity.mapVideoCoords(10f, 10f, 0, 1920, 1080, 2400));
        assertNull(ViewerActivity.mapVideoCoords(10f, 10f, 1080, 1920, 0, 2400));
    }
}
