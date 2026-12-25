package com.autovoice.server.navigationcap;

import com.autovoice.server.navigation.NavigationCity;
import com.autovoice.server.navigationcap.NavigationPlaceConstraintService.Constraints;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.Candidate;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.Place;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parsed search criteria and place-identity matching rules for a single navigation stop.
 */
record NavigationSearchCriteria(String query, String city, String district, String reference, String entrance,
                                String locationReferenceCity, boolean inferredCity) {
    private static final ObjectMapper JSON = new ObjectMapper();
    static final Pattern BROAD_AIRPORT_QUERY = Pattern.compile(
            "^(?:附近的?|周边的?|最近的?)?(?:国际)?(?:机场|飞机场)$");
    static final Pattern NAMED_AIRPORT_QUERY = Pattern.compile("^[\\p{IsHan}]{2,}机场$");
    static final Pattern LAKE_NAME = Pattern.compile(
            "([\\p{IsHan}]+湖)(?:公园|景区|风景区|生态旅游风景区|生态文化旅游区|风景名胜区)?");
    static final Pattern NEARBY_QUERY = Pattern.compile(
            ".*(?:附近|周边|最近|就近|旁边|离我近|离当前位置近).*", Pattern.CASE_INSENSITIVE);
    static final Pattern GENERIC_NEARBY_CATEGORY = Pattern.compile(
            "^(?:找|去|导航去|我要去)?(?:一家|一个|附近的?|周边的?|最近的?)?"
                    + "(?:咖啡(?:店|馆|厅)?|博物馆|科技馆|门店|加油站|充电站|停车场|洗车店|维修店|医院|药店|银行|"
                    + "厕所|卫生间|餐厅|饭店|酒店|宾馆|商场|超市|便利店|景区|公园|机场|飞机场)$");
    static final Pattern GENERIC_RAIL_STATION = Pattern.compile(
            "^(?:请|帮我|带我|我要)?(?:导航到|导航去|导航|去|找)?(?:离我最近的?|附近的?|周边的?|最近的?|就近的?)?(?:火车站|高铁站|动车站|铁路站)$");
    static final Pattern DESTINATION_PREFIX = Pattern.compile(
            "^(?:请)?(?:帮我)?(?:带我去|导航到|导航去|搜索|查找|找|去)(?=.{2,})");
    static final Pattern TERMINAL_NUMBER = Pattern.compile(
            "(?:t([1-9]\\d*)|([一二三四五六七八九1-9][0-9]*)号?航站楼)");
    static final Pattern REFERENCE_QUERY = Pattern.compile(
            "^(.+?)(?:附近|周边|旁边)(?:的)?(.+)$");
    static final Pattern ENTRANCE = Pattern.compile(
            "(?:t[1-9]\\d*|[一二三四五六七八九\\d]+号?(?:航站楼|出入口|出口|入口|门)|[东西南北](?:侧)?(?:出入口|出口|入口|门)|航站楼|出入口|出口|入口)");
    static final Pattern STREET_ADDRESS = Pattern.compile(
            ".*(?:路|街|道|巷|弄).*[0-9零一二三四五六七八九十百]+号(?:楼)?$");
    private static final Pattern SQUARE_BRANCH =
            Pattern.compile("^(.+广场)[(（]([\\p{IsHan}a-zA-Z0-9]{1,20}店)[)）]$");

    static String compact(String value) {
        return value == null ? "" : value.toLowerCase().replaceAll("[\\s，。！？、,.!?;；:：()（）_-]", "");
    }

    static boolean sameCity(String left, String right) {
        return compact(left).replaceFirst("市$", "").equals(compact(right).replaceFirst("市$", ""));
    }

    static boolean isRootAirport(String name) {
        return compact(name).endsWith("机场");
    }

    static boolean transportHub(String name) {
        return isRootAirport(name) || railStationName(name)
                && !name.matches(".*(?:加油|加气|服务|充电|换电|维修|快递|驿|派出所|救助|检测|汽车|客运|公交|地铁)站$");
    }

    static boolean railStationName(String name) {
        String value = compact(name);
        return value.endsWith("站") && !value.matches(".*(地铁|公交|货运|货场|售票|停车|酒店|宾馆|广场|商店|汽车站|客运站).*");
    }

    static boolean shouldSearchAround(String query) {
        String value = compact(query);
        return BROAD_AIRPORT_QUERY.matcher(value).matches()
                || GENERIC_RAIL_STATION.matcher(value).matches()
                || NEARBY_QUERY.matcher(value).matches()
                || GENERIC_NEARBY_CATEGORY.matcher(value).matches();
    }

    static boolean namesCity(String destination, String city) {
        Matcher prefix = NavigationCity.PREFIX.matcher(DESTINATION_PREFIX.matcher(destination.strip()).replaceFirst(""));
        return prefix.matches() && sameCity(city, prefix.group(1) != null ? prefix.group(1) : prefix.group(3));
    }

    static NavigationSearchCriteria parse(String destination, JsonNode args, Constraints conditions, boolean multiStop,
                                          boolean scopedStop) {
        String query = DESTINATION_PREFIX.matcher(destination.strip()).replaceFirst("");
        String city = args.path("city").asText("").strip();
        String district = args.path("district").asText("").strip();
        String reference = args.path("reference").asText("").strip();
        String entrance = args.path("entrance").asText("").strip();
        String locationReferenceCity = args.path("locationReferenceCity").asText("").strip();
        Matcher cityPrefix = NavigationCity.PREFIX.matcher(query);
        if (scopedStop && !cityPrefix.matches()) city = "";
        if (cityPrefix.matches()) {
            for (int group = 1; group <= cityPrefix.groupCount(); group += 2) {
                if (cityPrefix.group(group) == null) continue;
                if (city.isBlank() || multiStop && !sameCity(city, cityPrefix.group(group)))
                    city = cityPrefix.group(group);
                String remainder = cityPrefix.group(group + 1);
                String prefix = query.substring(0, query.length() - remainder.length());
                // 博物馆的城市前缀可属于专名；其他明确类别保留原有城市类别检索。
                if (prefix.endsWith("的") || compact(remainder).equals(compact(conditions.brand()))
                        || shouldSearchAround(remainder)
                        && !Set.of("博物馆", "科技馆").contains(compact(remainder))) query = remainder;
                break;
            }
        }
        Matcher relative = REFERENCE_QUERY.matcher(query);
        if (relative.matches()
                && !Set.of("我", "当前位置", "这里", "这儿", "车辆").contains(relative.group(1))) {
            String spokenReference = relative.group(1);
            if (reference.isBlank()) reference = spokenReference;
            if (matchesReferenceName(reference, spokenReference, city)) query = relative.group(2);
        }
        // Deictic model arguments identify the device location, never a named POI to geocode.
        if (Set.of("附近", "周边", "这里", "这儿", "当前位置", "当前地点", "我的位置", "我", "我附近", "车辆")
                .contains(compact(reference))) reference = "";
        if (entrance.isBlank()) {
            Matcher component = ENTRANCE.matcher(compact(query));
            if (component.find()) entrance = component.group();
        }
        boolean genericLocationQuery = entrance.isBlank() && (GENERIC_NEARBY_CATEGORY.matcher(compact(query)).matches()
                || GENERIC_RAIL_STATION.matcher(compact(query)).matches());
        boolean inferredCity = false;
        if (city.isBlank() && args.path("location").asText("").isBlank()
                && reference.isBlank() && genericLocationQuery && !locationReferenceCity.isBlank()) {
            city = locationReferenceCity;
            inferredCity = true;
        }
        return new NavigationSearchCriteria(query, city, district, reference, entrance, locationReferenceCity, inferredCity);
    }

    boolean isGenericLocationQuery() {
        return entrance.isBlank() && (GENERIC_NEARBY_CATEGORY.matcher(compact(query)).matches()
                || GENERIC_RAIL_STATION.matcher(compact(query)).matches());
    }

    String keywords() {
        String keyword = query;
        if (!entrance.isBlank() && !compact(query).contains(compact(entrance))) keyword += " " + entrance;
        return district.isBlank() ? keyword : district + " " + keyword;
    }

    boolean matchesArea(String name, String address, String resultCity, String resultDistrict) {
        if (!city.isBlank() && !resultCity.isBlank()
                && !city.replaceFirst("市$", "").equals(resultCity.replaceFirst("市$", ""))) return false;
        if (district.isBlank()) return true;
        if (!resultDistrict.isBlank()) return compact(resultDistrict).equals(compact(district));
        return compact(name + address).contains(compact(district));
    }

    boolean matchesReference(String name, String address) {
        String anchor = compact(reference);
        return matchesReferenceName(reference, name, city) || compact(address).equals(anchor)
                || !name.isBlank() && (compact(name + address).equals(anchor)
                    || compact(address + name).equals(anchor));
    }

    private static boolean matchesReferenceName(String reference, String name, String city) {
        String anchor = normalizeCityPrefix(reference, city);
        String candidate = normalizeCityPrefix(name, city);
        String cityName = compact(city).replaceFirst("市$", "");
        return candidate.equals(anchor)
                || !cityName.isBlank() && (candidate.equals(cityName + anchor)
                    || (cityName + candidate).equals(anchor));
    }

    boolean isStreetAddress() {
        return STREET_ADDRESS.matcher(query).matches();
    }

    boolean isNamedAirport() {
        return entrance.isBlank() && NAMED_AIRPORT_QUERY.matcher(compact(query)).matches()
                && !shouldSearchAround(query);
    }

    boolean matchesNamedAirport(String name, String resultCity, String alias) {
        String cityName = compact(resultCity.isBlank() ? city : resultCity).replaceFirst("市$", "");
        String requested = airportIdentity(query, cityName);
        String actual = airportIdentity(name, cityName);
        return isRootAirport(name) && (actual.equals(requested)
                || !cityName.isBlank() && actual.equals(cityName + requested)
                || hasAirportAlias(alias));
    }

    private static String airportIdentity(String name, String verifiedCity) {
        return normalizeCityPrefix(name, verifiedCity).replace("国际", "");
    }

    private static String normalizeCityPrefix(String name, String verifiedCity) {
        String value = compact(name);
        String cityName = compact(verifiedCity).replaceFirst("市$", "");
        // 仅归一已知城市前缀的行政后缀，不删除机场专名内部的“市”。
        if (!cityName.isBlank() && value.startsWith(cityName + "市")) {
            return cityName + value.substring(cityName.length() + 1);
        }
        return value;
    }

    boolean hasAirportAlias(String alias) {
        return java.util.Arrays.stream(alias.split("[;；,，|]"))
                .map(NavigationSearchCriteria::compact).anyMatch(compact(query)::equals);
    }

    boolean isChargingStation() {
        return query.contains("充电站");
    }

    boolean acceptsGeocode(Candidate point) {
        if (!city.isBlank() && !point.city().isBlank()
                && !city.replaceFirst("市$", "").equals(point.city().replaceFirst("市$", ""))) return false;
        if (isNamedAirport() && city.isBlank()) {
            return compact(point.address()).replace("国际", "").contains(compact(query).replace("国际", ""));
        }
        return entrance.isBlank() && !isStreetAddress()
                || matches(point.name().isBlank() ? point.address() : point.name(),
                    point.address(), point.city(), point.district());
    }

    boolean canEnrich(Place place) {
        if (isNamedAirport()) {
            String placeCity = place.city().isBlank() ? city : place.city();
            // 身份仍须在同一 ID 详情内核验；搜索摘要可能缺少城市/登记别名。
            return isRootAirport(place.name())
                    && (airportIdentity(place.name(), placeCity).endsWith(airportIdentity(query, placeCity))
                        || hasAirportAlias(place.alias()))
                    && matchesArea(place.name(), place.address(), place.city(), place.district());
        }
        // 搜索摘要可省略城市和坐标。此处只决定是否按同一 POI ID 补查详情；
        // 最终候选仍由 matches 用详情里的城市、名称和坐标严格核验。
        if (isNamedSquare() && place.city().isBlank() && !city.isBlank()
                && matchesSquare(place.name(), city)) {
            return matchesArea(place.name(), place.address(), place.city(), place.district());
        }
        return matches(place.name(), place.address(), place.city(), place.district());
    }

    boolean needsVerifiedSquareCity(Place place) {
        // 通过城市前缀归一才进入详情补查的摘要，不能再靠详情的完整拼写绕过城市证据。
        return isNamedSquare() && place.city().isBlank() && !city.isBlank()
                && !compact(query).equals(compact(place.name()));
    }

    boolean isExactPlace() {
        if (!entrance.isBlank() || isStreetAddress() || isNamedAirport() || shouldSearchAround(query)) return false;
        return NavigationCity.PREFIX.matcher(query).matches() && !query.endsWith("的地方")
                || compact(query).matches(".+(?:站|博物馆)(?:[^馆]*馆)?$") || isNamedSquare()
                || LAKE_NAME.matcher(compact(query)).matches() || compact(query).matches(".+湖绿道");
    }

    boolean isNamedSquare() {
        return compact(query).matches(".+广场$");
    }

    private static String squareIdentity(String name, String verifiedCity) {
        String value = normalizeCityPrefix(name, verifiedCity);
        String cityName = compact(verifiedCity).replaceFirst("市$", "");
        if (!cityName.isBlank() && value.startsWith(cityName)) {
            String remainder = value.substring(cityName.length());
            // 城市限定可前置于广场专名；删除后必须仍有专名，不能把“北京广场”变成类别“广场”。
            if (remainder.matches(".+广场$")) return remainder;
        }
        return value;
    }

    private boolean matchesSquare(String name, String verifiedCity) {
        String requested = squareIdentity(query, verifiedCity);
        if (requested.equals(squareIdentity(name, verifiedCity))) return true;
        // Only an explicit branch label on the exact square name. A suffix after
        // the parentheses (entrance, parking, shop) is a different POI.
        var branch = SQUARE_BRANCH.matcher(name.strip());
        return branch.matches() && requested.equals(squareIdentity(branch.group(1), verifiedCity))
                && !branch.group(2).matches(".*(?:停车|酒店|便利店|餐厅|药店|超市|地铁|公交|出入口).*");
    }

    boolean matchesExactPlace(String name, String resultCity) {
        String requested = compact(query);
        String actual = compact(name);
        if (actual.equals(requested)) return true;
        if (!resultCity.isBlank() && requested.matches("[东西南北]站")
                && normalizeCityPrefix(actual, resultCity).equals(compact(resultCity).replaceFirst("市$", "") + requested))
            return true;
        Matcher lake = LAKE_NAME.matcher(requested);
        // A specifically named park may have a local administrative prefix, but
        // never collapse it to a scenic area, gate, or the lake itself.
        if (lake.matches() && !resultCity.isBlank() && LAKE_NAME.matcher(actual).matches()
                && lakeIdentity(requested).equals(lakeIdentity(actual))) return true;
        if (lake.matches() && lake.group(1).equals(requested)) {
            Matcher candidate = LAKE_NAME.matcher(actual);
            if (!candidate.matches()) return false;
            return lakeIdentity(requested).equals(lakeIdentity(candidate.group(1)));
        }
        // 仅用供应方已核验的城市消除行政前缀，不泛化删除车站/大学/博物馆专名内的城市。
        if (isNamedSquare() && !resultCity.isBlank() && matchesSquare(name, resultCity)) return true;
        // 指定博物馆可列出其馆区，明确馆区则必须完全一致；附属停车/商店不是馆区。
        if (!requested.endsWith("博物馆") || !actual.startsWith(requested)) return false;
        String branch = actual.substring(requested.length());
        // A branch suffix has one terminal 馆. 东馆青铜馆 is an exhibition inside
        // a branch, not another destination for the parent museum query.
        return branch.matches("[\\p{IsHan}&&[^馆]]{1,16}馆")
                && !branch.matches(".*(?:停车|商店|餐|咖啡|酒店|地铁|公交|售票|纪念品|文创).*");
    }

    boolean matches(String name, String address, String resultCity, String resultDistrict) {
        return matches(name, address, resultCity, resultDistrict, "");
    }

    private String lakeIdentity(String name) {
        String area = compact(city).replaceFirst("市$", "");
        String normalized = normalizeCityPrefix(name, area);
        if (!area.isEmpty() && normalized.startsWith(area)) {
            String local = normalized.substring(area.length());
            if (local.length() > 1) return local;
        }
        return normalized;
    }

    boolean matches(String name, String address, String resultCity, String resultDistrict, String alias) {
        if (!matchesArea(name, address, resultCity, resultDistrict)) return false;
        if (isNamedAirport() && !matchesNamedAirport(name, resultCity, alias)) return false;
        if (isExactPlace() && !matchesExactPlace(name, resultCity)) return false;
        if (isChargingStation() && !name.matches(".*(?:充电站|充电桩|充电中心|超充|充电场).*")) return false;
        String normalizedName = compact(name);
        String normalizedAddress = compact(address);
        if (!entrance.isBlank()) {
            String normalizedQuery = compact(query);
            String requested = entranceKey(compact(entrance));
            Matcher queryComponent = ENTRANCE.matcher(normalizedQuery);
            String base = normalizedQuery;
            String extra = "";
            if (queryComponent.find()) {
                base = normalizedQuery.substring(0, queryComponent.start());
                extra = normalizedQuery.substring(queryComponent.end()).replaceFirst("^航站楼", "");
            }

            Matcher component = ENTRANCE.matcher(normalizedName);
            boolean matchesEntrance = false;
            while (component.find()) {
                if (!entranceKey(component.group()).equals(requested)) continue;
                String tail = normalizedName.substring(component.end()).replaceFirst("^航站楼", "");
                if (tail.equals(extra)) {
                    matchesEntrance = true;
                    break;
                }
            }
            if (!matchesEntrance) return false;
            if (!base.isBlank() && !normalizedName.replace("国际", "").contains(base.replace("国际", ""))) {
                return false;
            }
        }
        return !isStreetAddress() || normalizedName.contains(compact(query))
                || normalizedAddress.contains(compact(query));
    }

    private static String entranceKey(String value) {
        Matcher terminal = TERMINAL_NUMBER.matcher(value.replaceFirst("^(t[1-9][0-9]*)航站楼$", "$1"));
        if (!terminal.matches()) return value;
        String number = terminal.group(1) == null ? terminal.group(2) : terminal.group(1);
        if (number.length() == 1) {
            int chinese = "一二三四五六七八九".indexOf(number);
            if (chinese >= 0) number = Integer.toString(chinese + 1);
        }
        return "t" + number;
    }

    ObjectNode toJson() {
        return JSON.createObjectNode().put("query", query).put("city", inferredCity ? "" : city)
                .put("district", district).put("reference", reference).put("entrance", entrance);
    }
}
