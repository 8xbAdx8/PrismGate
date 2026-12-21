package com.prismgate.gateway.domain.enums;

/**
 * 通用实体启用状态。
 */
public enum EntityStatus {
    ENABLED,
    DISABLED;

    public static EntityStatus fromString(String value) {
        if (value == null) {
            return DISABLED;
        }
        try {
            return EntityStatus.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return DISABLED;
        }
    }

    public boolean isEnabled() {
        return this == ENABLED;
    }
}
