package com.cebp.fleet.common;

import java.util.regex.Pattern;

/**
 * ID formats from api/fleet-api.yaml, checked at the edge so a malformed ID is a 400 rather than a
 * "not found" or an empty list. Rider IDs have no spec pattern yet; RIDER is the rule the team approved.
 */
public final class Ids {
    public static final Pattern VEHICLE = Pattern.compile("^veh_[A-Za-z0-9_-]+$");
    public static final Pattern ZONE = Pattern.compile("^zone_[A-Za-z0-9_-]+$");
    public static final Pattern RENTAL = Pattern.compile("^rnt_[A-Za-z0-9_-]+$");
    public static final Pattern MAINTENANCE = Pattern.compile("^mnt_[A-Za-z0-9_-]+$");
    public static final Pattern RIDER = Pattern.compile("^rider-[A-Za-z0-9_-]{1,60}$");

    private Ids() {}

    /** A required ID (path variable): it must match the pattern. */
    public static String require(String field, String value, Pattern pattern) {
        if (value == null || !pattern.matcher(value).matches()) {
            throw new BadRequestException(field, "has an invalid format");
        }
        return value;
    }

    /** An optional filter: absent or blank means no filter; anything else must match the pattern. */
    public static String optional(String field, String value, Pattern pattern) {
        if (value == null || value.isBlank()) return value;
        return require(field, value, pattern);
    }
}
