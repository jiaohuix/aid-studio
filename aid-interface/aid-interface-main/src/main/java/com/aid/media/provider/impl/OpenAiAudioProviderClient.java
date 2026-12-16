package com.aid.media.provider.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONUtil;
import com.aid.common.constant.HttpConstants;
import com.aid.common.exception.ServiceException;
import com.aid.common.oss.entity.UploadResult;
import com.aid.common.oss.factory.OssFactory;
import com.aid.domain.vo.AiModelConfigVo;
import com.aid.media.dto.MediaAudioGenerateRequest;
import com.aid.media.provider.AudioProviderClient;
import com.aid.media.provider.ModelCodeResolver;
import com.aid.media.provider.ProviderErrorSanitizer;
import com.aid.media.provider.ProviderSubmissionFailures;
import com.aid.media.provider.ProviderSubmitResult;
import com.aid.media.provider.ProviderTaskResult;
import com.aid.media.provider.SubmitTimeoutResolver;
import com.aid.media.util.AudioDurationProber;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * OpenAI 兼容语音合成 Provider：{@code POST /v1/audio/speech}，同步返回音频字节。
 *
 * <p>适用于 AudioCPP（qwen3-base / qwen3-voicedesign）以及任何遵循
 * {@code {model,input,voice,language,instructions,seed,options}} 请求体、
 * 直接返回 {@code audio/wav}（或 mp3）二进制流的服务。协议本身不定义异步任务，
 * 因此 {@link #usesSynchronousExecution} 为 true；结果统一落到平台对象存储后再返回成功。</p>
 */
@Slf4j
@Component
public class OpenAiAudioProviderClient implements AudioProviderClient {

    public static final String PROTOCOL = "openai-audio";

    private static final String DEFAULT_API_SUFFIX = "/v1/audio/speech";
    private static final int DEFAULT_TIMEOUT_MS = 180_000;
    private static final int MAX_AUDIO_BYTES = 32 * 1024 * 1024;
    private static final Set<String> PROVIDER_CODES = Set.of("local-audio", "openai");

    @Override
    public String protocol() {
        return PROTOCOL;
    }

    @Override
    public boolean supportsProviderCode(String providerCode) {
        return providerCode != null
                && PROVIDER_CODES.contains(providerCode.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * 不以模型名做弱匹配：本地模型名（qwen3-base 等）不携带 openai 关键字，
     * 路由应由 provider_code 或模型能力协议绑定明确指定。
     */
    @Override
    public boolean supportsModel(String modelName) {
        return false;
    }

    @Override
    public boolean usesSynchronousExecution(AiModelConfigVo config, MediaAudioGenerateRequest request) {
        return true;
    }

    @Override
    public void validate(AiModelConfigVo config, MediaAudioGenerateRequest request, boolean verifyMetadata) {
        if (config == null || StrUtil.isBlank(config.getBaseUrl())) {
            throw new ServiceException("语音合成地址未配置");
        }
        if (request == null || StrUtil.isBlank(request.getTtsText())) {
            throw new ServiceException("配音文本不能为空");
        }
        String model = ModelCodeResolver.resolveUpstreamModel(config, request.getModelName());
        if (StrUtil.isBlank(model)) {
            throw new ServiceException("语音合成模型未配置");
        }
        // 仅做本地参数预检；音色是否必填由 capability.ttsVoiceRequired 统一校验。
    }

    @Override
    public ProviderSubmitResult submit(AiModelConfigVo config, MediaAudioGenerateRequest request) {
        validate(config, request, false);
        String model = ModelCodeResolver.resolveUpstreamModel(config, request.getModelName());
        Map<String, Object> body = buildRequestBody(config, request, model);
        String json = JSONUtil.toJsonStr(
                com.aid.model.definition.ModelConfiguredRequestBody.apply(config, body, request));
        String url;
        try {
            url = com.aid.common.utils.ProviderEndpointUtils.buildSubmitUrl(
                    config.getBaseUrl(), StrUtil.blankToDefault(config.getApiSuffix(), DEFAULT_API_SUFFIX));
        } catch (IllegalArgumentException invalid) {
            throw ProviderSubmissionFailures.notSent("语音合成地址无效");
        }

        int status;
        byte[] bytes;
        String contentType;
        try (HttpResponse response = post(url, config, json, request)) {
            status = response.getStatus();
            contentType = StrUtil.nullToEmpty(response.header(HttpConstants.HEADER_CONTENT_TYPE));
            bytes = response.bodyBytes();
        } catch (Exception ex) {
            log.warn("OpenAI audio speech request outcome unknown, model={}, errorType={}",
                    config.getModelCode(), ex.getClass().getSimpleName());
            return ProviderSubmissionFailures.unknownResponse("语音合成结果未知");
        }

        if (status < 200 || status >= 300) {
            String errorBody = bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
            return ProviderSubmissionFailures.httpResponse(status, errorBody, config.getModelCode());
        }
        String normalizedType = contentType.toLowerCase(Locale.ROOT);
        if (normalizedType.startsWith("application/json") || normalizedType.startsWith("text/")) {
            String errorBody = bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
            // 少数网关以 200 返回 {"error":...}；确认没有音频字节后按明确拒绝处理。
            return ProviderSubmissionFailures.reportedFailure(errorBody, config.getModelCode());
        }
        if (bytes == null || bytes.length == 0) {
            return ProviderSubmissionFailures.unknownResponse("语音合成未返回音频");
        }
        if (bytes.length > MAX_AUDIO_BYTES) {
            return ProviderSubmissionFailures.reportedFailure("语音产物过大", config.getModelCode());
        }

        String format = detectFormat(bytes, normalizedType);
        String mime = switch (format) {
            case "mp3" -> "audio/mpeg";
            case "ogg" -> "audio/ogg";
            case "pcm" -> "audio/pcm";
            default -> "audio/wav";
        };
        Integer durationMs = AudioDurationProber.probeDurationMs(bytes);
        Long audioDurationMs = durationMs == null || durationMs <= 0 ? null : durationMs.longValue();

        if (request.isPreviewMode()) {
            return ProviderSubmitResult.builder()
                    .audioBase64(Base64.getEncoder().encodeToString(bytes))
                    .audioDurationMs(audioDurationMs)
                    .rawResponse("{\"preview\":true,\"bytes\":" + bytes.length + "}")
                    .build();
        }

        String ossUrl;
        try {
            UploadResult uploaded = OssFactory.instance().uploadSuffix(bytes, "." + format, mime);
            ossUrl = uploaded == null ? null : uploaded.getUrl();
        } catch (Exception ex) {
            log.error("OpenAI audio speech OSS upload failed, model={}, bytes={}, errorType={}",
                    config.getModelCode(), bytes.length, ex.getClass().getSimpleName());
            ossUrl = null;
        }
        if (StrUtil.isBlank(ossUrl)) {
            return ProviderSubmitResult.builder()
                    .submissionErrorMessage("语音产物保存失败")
                    .rawResponse(ProviderErrorSanitizer.safeMessage("语音产物保存失败", "语音产物保存失败"))
                    .build();
        }
        log.info("OpenAI audio speech succeeded, model={}, upstreamModel={}, bytes={}, format={}, durationMs={}",
                config.getModelCode(), model, bytes.length, format, audioDurationMs);
        return ProviderSubmitResult.builder()
                .ossUrl(ossUrl)
                .audioDurationMs(audioDurationMs)
                .rawResponse("{\"bytes\":" + bytes.length + ",\"format\":\"" + format + "\"}")
                .build();
    }

    @Override
    public ProviderTaskResult query(AiModelConfigVo config, String providerTaskId) {
        return ProviderTaskResult.builder()
                .status("PROCESSING")
                .errorMessage("同步语音合成无上游查询状态")
                .querySuccessful(Boolean.FALSE)
                .terminalConfirmed(Boolean.FALSE)
                .build();
    }

    private static HttpResponse post(String url, AiModelConfigVo config, String json,
                                     MediaAudioGenerateRequest request) {
        HttpRequest http = HttpRequest.post(url)
                .header(HttpConstants.HEADER_CONTENT_TYPE, HttpConstants.CONTENT_TYPE_JSON, true)
                .body(json)
                .timeout(SubmitTimeoutResolver.resolveMs(config, DEFAULT_TIMEOUT_MS));
        if (StrUtil.isNotBlank(config.getApiKey())) {
            String header = StrUtil.blankToDefault(config.getAuthHeader(), HttpConstants.HEADER_AUTHORIZATION);
            String prefix = config.getAuthPrefix() == null ? HttpConstants.AUTH_BEARER_PREFIX : config.getAuthPrefix();
            http.header(header, prefix + config.getApiKey().trim(), true);
        }
        return http.execute();
    }

    private static Map<String, Object> buildRequestBody(AiModelConfigVo config,
                                                        MediaAudioGenerateRequest request, String model) {
        Map<String, Object> options = request.getOptions() == null ? Map.of() : request.getOptions();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("input", request.getTtsText());
        if (StrUtil.isNotBlank(request.getVoiceCode())) {
            body.put("voice", request.getVoiceCode().trim());
        }
        String language = optionText(options, "language");
        if (StrUtil.isBlank(language)) {
            language = request.getLanguage();
        }
        if (StrUtil.isNotBlank(language)) {
            body.put("language", protocolLanguage(language));
        }
        Object seed = options.get("seed");
        if (seed instanceof Number) {
            body.put("seed", seed);
        } else if (seed instanceof String seedText && StrUtil.isNotBlank(seedText)) {
            body.put("seed", parseInteger(seedText));
        } else if (seed != null && StrUtil.isNotBlank(String.valueOf(seed))) {
            body.put("seed", parseInteger(String.valueOf(seed)));
        }
        String instructions = optionText(options, "instructions");
        if (StrUtil.isBlank(instructions)) {
            instructions = optionText(options, "instruct");
        }
        if (StrUtil.isNotBlank(instructions)) {
            body.put("instructions", instructions);
        }
        if (options.get("options") instanceof Map<?, ?> modelOptions && !modelOptions.isEmpty()) {
            Map<String, Object> values = new LinkedHashMap<>();
            modelOptions.forEach((key, value) -> {
                if (key != null && value != null) {
                    values.put(String.valueOf(key), String.valueOf(value));
                }
            });
            if (!values.isEmpty()) {
                body.put("options", values);
            }
        }
        // 显式透传的同名 options 字段（如 language/seed/instructions）用于覆盖默认推导。
        return body;
    }

    private static Object parseInteger(String text) {
        try {
            return Integer.valueOf(text.trim());
        } catch (NumberFormatException ignored) {
            return text.trim();
        }
    }

    private static String optionText(Map<String, Object> options, String key) {
        Object value = options.get(key);
        return value == null ? null : StrUtil.trimToNull(String.valueOf(value));
    }

    /** AudioCPP 使用 Chinese/English 等语言名；平台常用 ISO 语言码，这里只做最小规范化。 */
    static String protocolLanguage(String raw) {
        String value = StrUtil.trimToNull(raw);
        if (value == null) {
            return null;
        }
        String normalized = value.toLowerCase(Locale.ROOT).replace('_', '-');
        if (normalized.equals("zh") || normalized.startsWith("zh-")) return "Chinese";
        if (normalized.equals("en") || normalized.startsWith("en-")) return "English";
        if (normalized.equals("ja") || normalized.startsWith("ja-")) return "Japanese";
        if (normalized.equals("ko") || normalized.startsWith("ko-")) return "Korean";
        if (normalized.equals("fr") || normalized.startsWith("fr-")) return "French";
        if (normalized.equals("de") || normalized.startsWith("de-")) return "German";
        if (normalized.equals("es") || normalized.startsWith("es-")) return "Spanish";
        if (normalized.equals("it") || normalized.startsWith("it-")) return "Italian";
        if (normalized.equals("pt") || normalized.startsWith("pt-")) return "Portuguese";
        if (normalized.equals("ru") || normalized.startsWith("ru-")) return "Russian";
        return value;
    }

    private static String detectFormat(byte[] bytes, String contentType) {
        if (isWav(bytes)) {
            return "wav";
        }
        if (bytes.length >= 3 && bytes[0] == 'I' && bytes[1] == 'D' && bytes[2] == '3') {
            return "mp3";
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xE0) == 0xE0) {
            return "mp3";
        }
        if (contentType.contains("mpeg") || contentType.contains("mp3")) {
            return "mp3";
        }
        if (contentType.contains("ogg") || contentType.contains("opus")) {
            return "ogg";
        }
        return "wav";
    }

    private static boolean isWav(byte[] bytes) {
        return bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'A' && bytes[10] == 'V' && bytes[11] == 'E';
    }
}
