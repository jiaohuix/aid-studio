package com.aid.media.provider.impl;

import com.aid.common.exception.ServiceException;
import com.aid.domain.vo.AiModelConfigVo;
import com.aid.media.dto.MediaVideoGenerateRequest;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LocalH3VideoProviderClientTest {

    private final LocalH3VideoProviderClient client = new LocalH3VideoProviderClient(null);

    @Test
    void normalizesDefaultDurationAndAspectRatio() {
        MediaVideoGenerateRequest request = new MediaVideoGenerateRequest();
        client.normalizeRequest(model(), request);
        assertEquals(5, request.getDurationSeconds());
        assertEquals("16:9", request.getAspectRatio());
    }

    @Test
    void acceptsDeployedFastStackContract() {
        client.validateRequest(model(), request("480P", "16:9", 5, null), false);
        MediaVideoGenerateRequest imageToVideo = request("832x480", "16:9", 5, "/profile/upload/frame.png");
        client.validateRequest(model(), imageToVideo, false);
    }

    @Test
    void rejectsUnsupportedLocalStackParameters() {
        assertThrows(ServiceException.class, () -> client.validateRequest(model(), request("720P", "16:9", 5, null), false));
        assertThrows(ServiceException.class, () -> client.validateRequest(model(), request("480P", "9:16", 5, null), false));
        assertThrows(ServiceException.class, () -> client.validateRequest(model(), request("480P", "16:9", 4, null), false));

        MediaVideoGenerateRequest withLastFrame = request("480P", "16:9", 5, "/profile/upload/frame.png");
        ((Map<String, Object>) withLastFrame.getOptions()).put("lastFrameImageUrl", "/profile/upload/end.png");
        assertThrows(ServiceException.class, () -> client.validateRequest(model(), withLastFrame, false));
    }

    @Test
    void rejectsMultipleReferenceImagesBeyondFirstFrame() {
        MediaVideoGenerateRequest request = request("480P", "16:9", 5, "/profile/upload/frame.png");
        @SuppressWarnings("unchecked")
        Map<String, Object> options = (Map<String, Object>) request.getOptions();
        options.put("referenceImages", List.of("/profile/upload/frame.png", "/profile/upload/other.png"));
        assertThrows(ServiceException.class, () -> client.validateRequest(model(), request, false));
    }

    private static AiModelConfigVo model() {
        AiModelConfigVo model = new AiModelConfigVo();
        model.setBaseUrl("http://127.0.0.1:8188");
        model.setModelCode("local-h3-video");
        return model;
    }

    private static MediaVideoGenerateRequest request(String resolution, String ratio, int duration, String imageUrl) {
        MediaVideoGenerateRequest request = new MediaVideoGenerateRequest();
        request.setPrompt("雨夜街道，镜头缓慢推进");
        request.setDurationSeconds(duration);
        request.setAspectRatio(ratio);
        request.setImageUrl(imageUrl);
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("resolution", resolution);
        request.setOptions(options);
        return request;
    }
}
