package com.autovoice.server.navigation;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NavigationCityTest {
    @Test void understandsPrefectureNameWithoutAdministrativeSuffix() {
        assertTrue(NavigationCity.PREFIX.matcher("无锡东湖").matches());
        assertTrue(NavigationCity.PREFIX.matcher("齐齐哈尔的博物馆").matches());
        assertFalse(NavigationCity.PREFIX.matcher("东湖").matches());
    }

    @Test void loadsExactlyOneCityDictionary() throws Exception {
        var resources = NavigationCity.class.getClassLoader().getResources("navigation/prefecture-cities.txt");
        assertEquals(1, java.util.Collections.list(resources).size());
    }

    @Test void preservesCityAndDestinationCaptureGroups() {
        assertGroups("无锡东湖", "无锡", "东湖", null, null);
        assertGroups("齐齐哈尔市的博物馆", "齐齐哈尔", "博物馆", null, null);
        assertGroups("朝阳朝阳公园", "朝阳", "朝阳公园", null, null);
        assertGroups("南京市", "南京", "市", null, null);
        assertGroups("示例市的东湖", null, null, "示例市", "东湖");
        assertFalse(NavigationCity.PREFIX.matcher("南京").matches());
        assertFalse(NavigationCity.PREFIX.matcher("南站").matches());
        assertFalse(NavigationCity.PREFIX.matcher("示例东湖").matches());
    }

    private static void assertGroups(String input, String city, String place, String fallbackCity, String fallbackPlace) {
        var match = NavigationCity.PREFIX.matcher(input);
        assertTrue(match.matches(), input);
        assertEquals(4, match.groupCount(), input);
        assertEquals(city, match.group(1), input);
        assertEquals(place, match.group(2), input);
        assertEquals(fallbackCity, match.group(3), input);
        assertEquals(fallbackPlace, match.group(4), input);
    }
}
