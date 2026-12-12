package com.autovoice.server.contracts;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NavigationCityTest {
    @Test void understandsPrefectureNameWithoutAdministrativeSuffix() {
        assertTrue(NavigationCity.PREFIX.matcher("无锡东湖").matches());
        assertTrue(NavigationCity.PREFIX.matcher("齐齐哈尔的博物馆").matches());
        assertFalse(NavigationCity.PREFIX.matcher("东湖").matches());
    }
}
