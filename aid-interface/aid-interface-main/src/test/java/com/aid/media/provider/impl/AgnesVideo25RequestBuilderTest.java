package com.aid.media.provider.impl;

import com.aid.common.exception.ServiceException;
import com.aid.domain.vo.AiModelConfigVo;
import com.aid.media.dto.MediaVideoGenerateRequest;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AgnesVideo25RequestBuilderTest {

    @Test
    void acceptsCurrentOfficialSizes() {
        for (String size : new String[]{"720P", "1080P", "1K", "2K"}) {
            MediaVideoGenerateRequest request = textRequest(size);
            AgnesVideo25RequestBuilder.validateFullRequest(model("agnes-video-2.5", "text_to_video"), request);
            Map<String, Object> body = AgnesVideo25RequestBuilder.buildSubmissionBody(
                    "agnes-video-2.5", model("agnes-video-2.5", "text_to_video"), request);
            assertEquals(size, body.get("size"));
            assertEquals("text", body.get("mode"));
            assertEquals("5", body.get("seconds"));
        }
    }

    @Test
    void rejectsRetired960pSize() {
        MediaVideoGenerateRequest request = textRequest("960P");
        assertThrows(ServiceException.class, () -> AgnesVideo25RequestBuilder.validateFullRequest(
                model("agnes-video-2.5", "text_to_video"), request));
    }

    @Test
    void flashStillOnlyAccepts720p() {
        AgnesVideo25RequestBuilder.validateFullRequest(
                model("agnes-video-2.5-flash", "text_to_video"), textRequest("720P"));
        assertThrows(ServiceException.class, () -> AgnesVideo25RequestBuilder.validateFullRequest(
                model("agnes-video-2.5-flash", "text_to_video"), textRequest("1080P")));
    }

    @Test
    void queryUrlCarriesModelNameForAllModes() {
        assertEquals("https://example.invalid/agnesapi?video_id=v1&model_name=agnes-video-2.5",
                AgnesVideo25RequestBuilder.appendModelName(
                        "https://example.invalid/agnesapi?video_id=v1", "agnes-video-2.5"));
        // text 模式可不带 model_name，但带上也合法；已经带过时不重复追加。
        assertEquals("https://example.invalid/agnesapi?video_id=v1&model_name=agnes-video-2.5",
                AgnesVideo25RequestBuilder.appendModelName(
                        "https://example.invalid/agnesapi?video_id=v1&model_name=agnes-video-2.5", "agnes-video-2.5"));
    }

    private static AiModelConfigVo model(String modelCode, String generateMode) {
        AiModelConfigVo model = new AiModelConfigVo();
        model.setRealModelCode(modelCode);
        model.setGenerateMode(generateMode);
        return model;
    }

    private static MediaVideoGenerateRequest textRequest(String size) {
        MediaVideoGenerateRequest request = new MediaVideoGenerateRequest();
        request.setPrompt("雨后的未来城市街道，霓虹倒映在湿润路面，电影级缓慢推镜");
        request.setDurationSeconds(5);
        request.setAspectRatio("16:9");
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("resolution", size);
        request.setOptions(options);
        return request;
    }
}
