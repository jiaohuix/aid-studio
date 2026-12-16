package com.aid.media.provider.impl;

import com.aid.common.exception.ServiceException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QwenImageProviderClientTest {

    @Test
    void mapsTierAndAspectRatioTo16AlignedPixels() {
        assertArrayEquals(new int[]{1024, 576}, QwenImageProviderClient.resolveDimensions("1K", "16:9"));
        assertArrayEquals(new int[]{1024, 1024}, QwenImageProviderClient.resolveDimensions("1K", "1:1"));
        assertArrayEquals(new int[]{576, 1024}, QwenImageProviderClient.resolveDimensions("1K", "9:16"));
        assertArrayEquals(new int[]{1024, 768}, QwenImageProviderClient.resolveDimensions("1K", "4:3"));
        assertArrayEquals(new int[]{1152, 2048}, QwenImageProviderClient.resolveDimensions("2K", "9:16"));
    }

    @Test
    void keepsExplicitSizeWhenNoRatioAndAdaptsToRatioWhenPresent() {
        assertArrayEquals(new int[]{832, 480}, QwenImageProviderClient.resolveDimensions("832x480", null));
        assertArrayEquals(new int[]{1024, 576}, QwenImageProviderClient.resolveDimensions("1024x1024", "16:9"));
        assertArrayEquals(new int[]{1024, 1024}, QwenImageProviderClient.resolveDimensions(null, null));
    }

    @Test
    void rejectsMalformedSizeOrRatio() {
        assertThrows(ServiceException.class, () -> QwenImageProviderClient.resolveDimensions("auto", null));
        assertThrows(ServiceException.class, () -> QwenImageProviderClient.resolveDimensions("0x1024", null));
        assertThrows(ServiceException.class, () -> QwenImageProviderClient.resolveDimensions("1K", "wide"));
        assertThrows(ServiceException.class, () -> QwenImageProviderClient.resolveDimensions("512x512", "16:0"));
    }
}
