package io.github.deepyc.power.domain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class QualityTest {

    @Test
    void namesMapToConstants() {
        assertEquals("GOOD", Quality.name(Quality.GOOD));
        assertEquals("STALE", Quality.name(Quality.STALE));
        assertEquals("BAD", Quality.name(Quality.BAD));
    }

    @Test
    void unknownValueDoesNotThrow() {
        assertEquals("UNKNOWN", Quality.name(9));
        assertEquals("UNKNOWN", Quality.name(-1));
    }
}
