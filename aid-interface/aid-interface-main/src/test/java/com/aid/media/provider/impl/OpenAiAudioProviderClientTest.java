package com.aid.media.provider.impl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class OpenAiAudioProviderClientTest {

    @Test
    void normalizesIsoLanguageCodesToAudioCppNames() {
        assertEquals("Chinese", OpenAiAudioProviderClient.protocolLanguage("zh-CN"));
        assertEquals("Chinese", OpenAiAudioProviderClient.protocolLanguage("zh_Hans"));
        assertEquals("English", OpenAiAudioProviderClient.protocolLanguage("en-US"));
        assertEquals("Japanese", OpenAiAudioProviderClient.protocolLanguage("ja-JP"));
        assertEquals("Chinese", OpenAiAudioProviderClient.protocolLanguage("Chinese"));
        assertNull(OpenAiAudioProviderClient.protocolLanguage("  "));
    }
}
