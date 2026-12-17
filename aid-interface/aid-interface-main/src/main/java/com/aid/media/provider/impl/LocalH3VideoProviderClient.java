package com.aid.media.provider.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONUtil;
import com.aid.common.aid.oss.util.MediaUrlResolver;
import com.aid.common.exception.ServiceException;
import com.aid.domain.vo.AiModelConfigVo;
import com.aid.media.dto.MediaVideoGenerateRequest;
import com.aid.media.provider.ProviderSubmissionFailures;
import com.aid.media.provider.ProviderResponseHelper;
import com.aid.media.provider.ProviderSubmitResult;
import com.aid.media.provider.ProviderTaskResult;
import com.aid.media.provider.VideoProviderClient;
import com.aid.media.util.MediaBytesFetcher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 本地 MiniMax-H3（ComfyUI + QuantFunc INT4 最快栈）视频 Provider。
 *
 * <p>直接使用 ComfyUI 原生异步接口：{@code POST /upload/image} → {@code POST /prompt}
 * → {@code GET /history/{prompt_id}} → {@code GET /view}。提交只返回 {@code prompt_id}，
 * 轮询、终态、素材归档与计费全部沿用 AID 统一视频任务编排；不在适配器内建任务表或轮询线程。</p>
 *
 * <p>默认工作流与本地已部署的最快栈一致：832x480 / 124 帧 / 24fps / 4 步，
 * 支持文生视频与首帧图生视频；尾帧、参考视频与参考音频不在本适配器首版能力内。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LocalH3VideoProviderClient implements VideoProviderClient {

    public static final String PROTOCOL = "local-h3-video";
    public static final String PROVIDER_CODE = "local-h3";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_IMAGE_BYTES = 50 * 1024 * 1024;
    private static final int DEFAULT_WIDTH = 832;
    private static final int DEFAULT_HEIGHT = 480;
    private static final int DEFAULT_LENGTH = 124;
    private static final double DEFAULT_FPS = 24.0;
    private static final int DEFAULT_STEPS = 4;
    private static final String DEFAULT_MODEL = "minimax_h3_fl2va_4step_quantfunc_int4_r128.safetensors";
    private static final String DEFAULT_ENCODER = "qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors";
    private static final String DEFAULT_VIDEO_VAE = "minimax_h3_video_vae_int8_convrot.safetensors";
    private static final String DEFAULT_AUDIO_VAE = "minimax_h3_audio_vae_fp32.safetensors";
    private static final Set<Integer> SUPPORTED_DURATIONS = Set.of(5);

    private final MediaUrlResolver mediaUrlResolver;

    @Override
    public String protocol() {
        return PROTOCOL;
    }

    @Override
    public boolean supportsProviderCode(String providerCode) {
        return PROVIDER_CODE.equalsIgnoreCase(StrUtil.trim(providerCode));
    }

    @Override
    public Integer fallbackMaxReferenceImages(AiModelConfigVo modelConfig) {
        return 1;
    }

    @Override
    public Integer fallbackMaxReferenceVideos(AiModelConfigVo modelConfig) {
        return 0;
    }

    @Override
    public void normalizeRequest(AiModelConfigVo modelConfig, MediaVideoGenerateRequest request) {
        if (request.getDurationSeconds() == null) {
            request.setDurationSeconds(5);
        }
        if (StrUtil.isBlank(request.getAspectRatio())) {
            request.setAspectRatio("16:9");
        }
    }

    @Override
    public void validateRequest(AiModelConfigVo modelConfig, MediaVideoGenerateRequest request) {
        validateRequest(modelConfig, request, false);
    }

    @Override
    public void validateRequest(AiModelConfigVo modelConfig, MediaVideoGenerateRequest request, boolean planned) {
        if (modelConfig == null || StrUtil.isBlank(modelConfig.getBaseUrl())) {
            throw new ServiceException("本地 H3 地址未配置");
        }
        validateBaseUrl(modelConfig.getBaseUrl());
        if (request == null) {
            throw new ServiceException("视频请求为空");
        }
        if (!planned && StrUtil.isBlank(request.getPrompt())) {
            throw new ServiceException("提示词不能为空");
        }
        Integer duration = request.getDurationSeconds();
        if (duration != null && !SUPPORTED_DURATIONS.contains(duration)) {
            throw new ServiceException("本地 H3 默认工作流仅支持 5 秒视频");
        }
        String resolution = firstText(request, "resolution", "size");
        if (StrUtil.isNotBlank(resolution)) {
            String normalized = resolution.trim().toUpperCase(Locale.ROOT);
            if (!Set.of("480P", "832X480").contains(normalized)) {
                throw new ServiceException("本地 H3 默认工作流仅支持 480P（832x480）");
            }
        }
        if (StrUtil.isNotBlank(request.getAspectRatio()) && !"16:9".equals(request.getAspectRatio().trim())) {
            throw new ServiceException("本地 H3 默认工作流仅支持 16:9");
        }
        if (StrUtil.isNotBlank(lastFrameUrl(request))) {
            throw new ServiceException("本地 H3 暂不支持尾帧控制");
        }
        if (request.getReferenceAudios() != null && !request.getReferenceAudios().isEmpty()) {
            throw new ServiceException("本地 H3 暂不支持参考音频");
        }
        if ((request.getReferenceVideoRecordIds() != null && !request.getReferenceVideoRecordIds().isEmpty())
                || (request.getResolvedReferenceVideos() != null && !request.getResolvedReferenceVideos().isEmpty())
                || hasOption(request, "referenceVideos") || hasOption(request, "videos")) {
            throw new ServiceException("本地 H3 暂不支持参考视频");
        }
        resolveFirstFrame(request);
    }

    @Override
    public ProviderSubmitResult submit(AiModelConfigVo modelConfig, MediaVideoGenerateRequest request) {
        validateRequest(modelConfig, request, false);
        String baseUrl = trimTrailingSlash(modelConfig.getBaseUrl());
        String firstFrame = resolveFirstFrame(request);
        String uploadedImage = null;
        try {
            if (firstFrame != null) {
                uploadedImage = uploadImage(baseUrl, firstFrame);
            }
            Map<String, Object> graph = buildGraph(request, uploadedImage);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("prompt", graph);
            payload.put("client_id", UUID.randomUUID().toString());
            String json = JSONUtil.toJsonStr(payload);
            String promptId;
            try (HttpResponse response = HttpRequest.post(baseUrl + "/prompt")
                    .header("Content-Type", "application/json")
                    .body(json)
                    .timeout(60_000)
                    .execute()) {
                if (!response.isOk()) {
                    return ProviderSubmissionFailures.httpResponse(
                            response.getStatus(), response.body(), modelConfig.getModelCode());
                }
                JsonNode root = MAPPER.readTree(response.body());
                promptId = ProviderResponseHelper.readText(root, "prompt_id");
                if (StrUtil.isBlank(promptId)) {
                    String error = ProviderResponseHelper.readText(root, "error.message", "error");
                    log.warn("Local H3 prompt submission missing prompt_id, model={}, hasError={}",
                            modelConfig.getModelCode(), StrUtil.isNotBlank(error));
                    return ProviderSubmissionFailures.unknownResponse(
                            StrUtil.blankToDefault(error, "本地 H3 未返回 prompt_id"));
                }
            } catch (ServiceException ex) {
                throw ex;
            } catch (Exception ex) {
                log.warn("Local H3 submit outcome unknown, model={}, errorType={}",
                        modelConfig.getModelCode(), ex.getClass().getSimpleName());
                return ProviderSubmissionFailures.unknownResponse("本地 H3 提交结果未知");
            }
            log.info("Local H3 video submitted, model={}, promptId={}, hasFirstFrame={}",
                    modelConfig.getModelCode(), promptId, uploadedImage != null);
            return ProviderSubmitResult.builder()
                    .providerTaskId(promptId)
                    .rawResponse("{\"prompt_id\":\"" + promptId + "\"}")
                    .build();
        } catch (ServiceException localFailure) {
            // 预检或素材读取失败发生在 /prompt 之前；按未提交上游处理并退款。
            return ProviderSubmissionFailures.localPreparationFailure(localFailure);
        }
    }

    @Override
    public ProviderTaskResult query(AiModelConfigVo modelConfig, String providerTaskId) {
        if (modelConfig == null || StrUtil.isBlank(modelConfig.getBaseUrl())) {
            return queryAnomaly("本地 H3 地址未配置", null);
        }
        if (StrUtil.isBlank(providerTaskId)) {
            return queryAnomaly("任务编号为空", null);
        }
        String baseUrl = trimTrailingSlash(modelConfig.getBaseUrl());
        String historyUrl = baseUrl + "/history/" + urlEncode(providerTaskId);
        JsonNode root;
        try (HttpResponse response = HttpRequest.get(historyUrl).timeout(30_000).execute()) {
            if (!response.isOk()) {
                log.warn("Local H3 history unavailable, promptId={}, httpStatus={}",
                        providerTaskId, response.getStatus());
                return queryAnomaly("本地 H3 查询暂不可用", null);
            }
            root = MAPPER.readTree(response.body());
        } catch (Exception ex) {
            log.warn("Local H3 history query failed, promptId={}, errorType={}",
                    providerTaskId, ex.getClass().getSimpleName());
            return queryAnomaly("本地 H3 查询暂不可用", null);
        }
        if (root == null || !root.isObject()) {
            return queryAnomaly("本地 H3 查询响应无法解析", null);
        }
        JsonNode entry = root.path(providerTaskId);
        if (entry.isMissingNode() || entry.isNull()) {
            return processing("queued");
        }
        JsonNode status = entry.path("status");
        String statusText = status.path("status_str").asText("");
        boolean completed = status.path("completed").asBoolean(false);
        if ("error".equalsIgnoreCase(statusText)) {
            String detail = executionError(status.path("messages"));
            return ProviderTaskResult.builder()
                    .status("FAILED")
                    .providerStatus("error")
                    .errorMessage("本地 H3 视频生成失败")
                    .rawErrorMessage(detail == null ? null
                            : com.aid.media.provider.ProviderErrorSanitizer.safeMessage(detail, "本地 H3 视频生成失败"))
                    .querySuccessful(Boolean.TRUE)
                    .terminalConfirmed(Boolean.TRUE)
                    .rawResponse("{\"status\":\"error\"}")
                    .build();
        }
        if (!completed) {
            return processing(statusText.isBlank() ? "running" : statusText);
        }
        OutputMedia media = findOutputMedia(entry.path("outputs"));
        if (media == null) {
            return queryAnomaly("本地 H3 已完成但未返回视频文件", statusText);
        }
        String viewUrl = baseUrl + "/view?filename=" + urlEncode(media.filename())
                + "&subfolder=" + urlEncode(media.subfolder() == null ? "" : media.subfolder())
                + "&type=" + urlEncode(media.type() == null ? "output" : media.type());
        return ProviderTaskResult.builder()
                .status("SUCCEEDED")
                .providerStatus("completed")
                .resultUrl(viewUrl)
                .resultUrls(List.of(viewUrl))
                .resultCount(1)
                .querySuccessful(Boolean.TRUE)
                .terminalConfirmed(Boolean.TRUE)
                .rawResponse("{\"status\":\"completed\"}")
                .build();
    }

    private static ProviderTaskResult processing(String providerStatus) {
        return ProviderTaskResult.builder()
                .status("PROCESSING")
                .providerStatus(providerStatus)
                .querySuccessful(Boolean.TRUE)
                .terminalConfirmed(Boolean.FALSE)
                .build();
    }

    private static ProviderTaskResult queryAnomaly(String message, String providerStatus) {
        return ProviderTaskResult.builder()
                .status("PROCESSING")
                .providerStatus(providerStatus)
                .errorMessage(message)
                .querySuccessful(Boolean.FALSE)
                .terminalConfirmed(Boolean.FALSE)
                .build();
    }

    private String uploadImage(String baseUrl, String source) {
        byte[] bytes = readImage(source);
        String filename = "aid_h3_frame" + imageExtension(bytes, source);
        try (HttpResponse response = HttpRequest.post(baseUrl + "/upload/image")
                .form("image", bytes, filename)
                .timeout(120_000)
                .execute()) {
            if (!response.isOk()) {
                throw new ServiceException("本地 H3 首帧上传失败");
            }
            JsonNode root = MAPPER.readTree(response.body());
            String name = ProviderResponseHelper.readText(root, "name", "data.name");
            if (StrUtil.isBlank(name)) {
                throw new ServiceException("本地 H3 首帧上传未返回文件名");
            }
            return name;
        } catch (ServiceException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Local H3 upload image failed, errorType={}", ex.getClass().getSimpleName());
            throw new ServiceException("本地 H3 首帧上传失败");
        }
    }

    private byte[] readImage(String source) {
        if (source.startsWith("data:")) {
            int comma = source.indexOf(',');
            if (comma > 0) {
                try {
                    return Base64.getDecoder().decode(source.substring(comma + 1));
                } catch (IllegalArgumentException invalid) {
                    throw new ServiceException("首帧素材解码失败");
                }
            }
        }
        // Platform storyboards hand us the fully qualified public URL of a managed asset.
        // PublicMediaHttp deliberately rejects private/loopback destinations, while the
        // upload itself is already a local file. Normalize a site URL back to its managed
        // /profile path and let MediaBytesFetcher read the authorized local upload.
        String fetchSource = source;
        if (source.startsWith("http://") || source.startsWith("https://")) {
            String relative = mediaUrlResolver.toRelativePath(source);
            if (relative != null && relative.startsWith("/profile/")) {
                fetchSource = relative;
            } else {
                try {
                    String path = URI.create(source).getPath();
                    if (path != null && path.startsWith("/profile/")) {
                        fetchSource = path;
                    }
                } catch (IllegalArgumentException ignored) {
                    // Not a syntactically valid URL; MediaBytesFetcher will report it as unreadable.
                }
            }
        }
        MediaBytesFetcher.Content content = MediaBytesFetcher.fetch(fetchSource, MAX_IMAGE_BYTES, 120_000);
        if ((content.isEmpty() || content.truncated()) && source.startsWith("/")) {
            String full = mediaUrlResolver.toFullUrl(source);
            if (StrUtil.isNotBlank(full) && !full.equals(source)) {
                content = MediaBytesFetcher.fetch(full, MAX_IMAGE_BYTES, 120_000);
            }
        }
        if (content.isEmpty() || content.truncated()) {
            log.warn("Local H3 first frame fetch failed, localUpload={}, httpStatus={}, failureKind={}, truncated={}",
                    fetchSource.startsWith("/profile/"), content.httpStatus(), content.failureKind(), content.truncated());
            throw new ServiceException("首帧素材读取失败");
        }
        return content.bytes();
    }

    private static String imageExtension(byte[] bytes, String source) {
        if (bytes.length >= 8 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            return ".png";
        }
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8) {
            return ".jpg";
        }
        if (bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return ".webp";
        }
        String lower = StrUtil.nullToEmpty(source).toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return ".jpg";
        if (lower.endsWith(".webp")) return ".webp";
        return ".png";
    }

    static Map<String, Object> buildGraph(MediaVideoGenerateRequest request, String imageName) {
        Map<String, Object> options = request.getOptions() == null ? Map.of() : request.getOptions();
        String model = firstText(options, "h3Model", DEFAULT_MODEL);
        String encoder = firstText(options, "h3Encoder", DEFAULT_ENCODER);
        String videoVae = firstText(options, "h3VideoVae", DEFAULT_VIDEO_VAE);
        String audioVae = firstText(options, "h3AudioVae", DEFAULT_AUDIO_VAE);
        int steps = intOption(options, "steps", "h3Steps", DEFAULT_STEPS);
        long seed = longOption(options, "seed", ThreadLocalRandom.current().nextLong(1, 1_000_000_000L));
        String prefix = "aid_h3_" + UUID.randomUUID().toString().replace("-", "");
        // H3 generates picture and sound jointly. AID bypasses its TTS dubbing
        // fallback when the model declares supportsAudio; only an explicit
        // audio=false request omits the audio branch (mirrors the CLI --no-audio
        // workflow). Default/null keeps the native soundtrack.
        boolean generateAudio = !Boolean.FALSE.equals(request.getAudio());

        Map<String, Map<String, Object>> graph = new LinkedHashMap<>();
        Map<String, Object> loader = new LinkedHashMap<>();
        loader.put("transformer", model);
        loader.put("model_config", "minimax-h3-fl2va");
        loader.put("attention_backend", firstText(options, "h3Attention", "auto"));
        loader.put("sparse_attn", firstText(options, "h3Sparse", "off"));
        loader.put("step_cache", 0.0);
        loader.put("block_cache", 0.0);
        loader.put("quality_enhance", false);
        loader.put("audio_enhance", false);
        loader.put("pinned_memory", false);
        graph.put("1", node("QuantFuncH3Loader", loader));
        graph.put("3", node("MiniMaxH3SigmaShift", mapOf(
                "model", ref("1"), "shift_video", 6.0, "shift_audio", 3.0)));
        graph.put("4", node("CLIPLoader", mapOf(
                "clip_name", encoder, "type", "minimax", "device", "default")));
        graph.put("6", node("VAELoader", mapOf("vae_name", videoVae)));
        if (generateAudio)
        {
            graph.put("7", node("VAELoader", mapOf("vae_name", audioVae)));
        }
        Map<String, Object> conditioning = new LinkedHashMap<>();
        conditioning.put("clip", ref("4"));
        conditioning.put("vae", ref("6"));
        conditioning.put("prompt", request.getPrompt());
        conditioning.put("width", DEFAULT_WIDTH);
        conditioning.put("height", DEFAULT_HEIGHT);
        conditioning.put("length", DEFAULT_LENGTH);
        if (imageName != null) {
            graph.put("8", node("LoadImage", mapOf("image", imageName)));
            conditioning.put("first_frame", ref("8"));
        }
        graph.put("10", node("MiniMaxH3ImageToVideo", conditioning));
        graph.put("11", node("RandomNoise", mapOf("noise_seed", seed)));
        graph.put("12", node("KSamplerSelect", mapOf("sampler_name", "res_multistep")));
        graph.put("13", node("BasicScheduler", mapOf(
                "model", ref("3"), "scheduler", "simple", "steps", steps, "denoise", 1.0)));
        graph.put("14", node("BasicGuider", mapOf("model", ref("3"), "conditioning", ref("10"))));
        graph.put("15", node("SamplerCustomAdvanced", mapOf(
                "noise", ref("11"), "guider", ref("14"), "sampler", ref("12"),
                "sigmas", ref("13"), "latent_image", ref("10", 1))));
        graph.put("16", node("VAEDecode", mapOf("samples", ref("15"), "vae", ref("6"))));
        if (generateAudio)
        {
            graph.put("17", node("VAEDecodeAudio", mapOf("samples", ref("15"), "vae", ref("7"))));
        }
        Map<String, Object> createVideo = new LinkedHashMap<>();
        createVideo.put("images", ref("16"));
        createVideo.put("fps", DEFAULT_FPS);
        if (generateAudio)
        {
            createVideo.put("audio", ref("17"));
        }
        graph.put("18", node("CreateVideo", createVideo));
        graph.put("19", node("SaveVideo", mapOf(
                "video", ref("18"), "filename_prefix", prefix, "format", "mp4", "codec", "h264")));
        // 保持与 ComfyUI API 格式一致的原始 Map 结构。
        Map<String, Object> result = new LinkedHashMap<>();
        graph.forEach((key, value) -> result.put(key, value));
        return result;
    }

    private static Map<String, Object> node(String classType, Map<String, Object> inputs) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("class_type", classType);
        node.put("inputs", inputs);
        return node;
    }

    private static List<Object> ref(String nodeId) {
        return ref(nodeId, 0);
    }

    private static List<Object> ref(String nodeId, int output) {
        List<Object> ref = new ArrayList<>(2);
        ref.add(nodeId);
        ref.add(output);
        return ref;
    }

    private static Map<String, Object> mapOf(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            map.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return map;
    }

    private static String resolveFirstFrame(MediaVideoGenerateRequest request) {
        Map<String, Object> options = request.getOptions();
        LinkedHashSet<String> references = new LinkedHashSet<>();
        if (options != null) {
            addUrls(references, options.get("referenceImages"));
            addUrls(references, options.get("images"));
        }
        String imageUrl = StrUtil.trimToNull(request.getImageUrl());
        if (imageUrl != null) {
            references.remove(imageUrl);
            if (!references.isEmpty()) {
                throw new ServiceException("本地 H3 仅支持首帧图生视频，不支持额外参考图");
            }
            return imageUrl;
        }
        if (references.size() > 1) {
            throw new ServiceException("本地 H3 仅支持首帧图生视频，不支持多张参考图");
        }
        return references.isEmpty() ? null : references.iterator().next();
    }

    private static void addUrls(Set<String> target, Object value) {
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    String url = StrUtil.trimToNull(String.valueOf(item));
                    if (url != null) {
                        target.add(url);
                    }
                }
            }
        }
    }

    private static String lastFrameUrl(MediaVideoGenerateRequest request) {
        Map<String, Object> options = request.getOptions();
        if (options == null) {
            return null;
        }
        for (String key : List.of("lastFrameImageUrl", "endImageUrl", "end_image_url")) {
            Object value = options.get(key);
            if (value != null && StrUtil.isNotBlank(String.valueOf(value))) {
                return String.valueOf(value);
            }
        }
        return null;
    }

    private static boolean hasOption(MediaVideoGenerateRequest request, String key) {
        Object value = request.getOptions() == null ? null : request.getOptions().get(key);
        if (value instanceof List<?> list) {
            return !list.isEmpty();
        }
        return value != null && StrUtil.isNotBlank(String.valueOf(value));
    }

    private static String firstText(MediaVideoGenerateRequest request, String... keys) {
        return firstText(request.getOptions() == null ? Map.of() : request.getOptions(), keys);
    }

    private static String firstText(Map<String, Object> options, String key, String fallback) {
        Object value = options.get(key);
        return value == null || StrUtil.isBlank(String.valueOf(value))
                ? fallback : String.valueOf(value).trim();
    }

    private static String firstText(Map<String, Object> options, String... keys) {
        for (String key : keys) {
            Object value = options.get(key);
            if (value != null && StrUtil.isNotBlank(String.valueOf(value))) {
                return String.valueOf(value).trim();
            }
        }
        return null;
    }

    private static int intOption(Map<String, Object> options, String key, String alias, int fallback) {
        Object value = options.get(key);
        if (value == null || StrUtil.isBlank(String.valueOf(value))) {
            value = options.get(alias);
        }
        if (value == null || StrUtil.isBlank(String.valueOf(value))) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException invalid) {
            throw new ServiceException("视频参数无效");
        }
    }

    private static long longOption(Map<String, Object> options, String key, long fallback) {
        Object value = options.get(key);
        if (value == null || StrUtil.isBlank(String.valueOf(value))) {
            return fallback;
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException invalid) {
            throw new ServiceException("视频随机种子无效");
        }
    }

    private static OutputMedia findOutputMedia(JsonNode node) {
        List<OutputMedia> candidates = new ArrayList<>();
        collectMedia(node, candidates);
        if (candidates.isEmpty()) {
            return null;
        }
        for (OutputMedia candidate : candidates) {
            String lower = candidate.filename().toLowerCase(Locale.ROOT);
            if (lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mov")) {
                return candidate;
            }
        }
        return candidates.get(0);
    }

    private static void collectMedia(JsonNode node, List<OutputMedia> out) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            JsonNode filename = node.get("filename");
            if (filename != null && filename.isTextual() && StrUtil.isNotBlank(filename.asText())) {
                out.add(new OutputMedia(filename.asText(),
                        node.path("subfolder").asText(""),
                        node.path("type").asText("output")));
                return;
            }
            node.fields().forEachRemaining(entry -> collectMedia(entry.getValue(), out));
        } else if (node.isArray()) {
            node.forEach(item -> collectMedia(item, out));
        }
    }

    private static String executionError(JsonNode messages) {
        if (messages == null || !messages.isArray()) {
            return null;
        }
        for (JsonNode message : messages) {
            if (message.isArray() && message.size() >= 2
                    && "execution_error".equals(message.get(0).asText())) {
                JsonNode detail = message.get(1);
                String text = ProviderResponseHelper.readText(detail,
                        "exception_message", "message", "exception_type");
                if (StrUtil.isNotBlank(text)) {
                    return text;
                }
            }
        }
        return null;
    }

    private static void validateBaseUrl(String baseUrl) {
        try {
            URI uri = URI.create(baseUrl.trim());
            if (uri.getHost() == null || !("http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme()))) {
                throw new ServiceException("本地 H3 地址无效");
            }
        } catch (IllegalArgumentException invalid) {
            throw new ServiceException("本地 H3 地址无效");
        }
    }

    private static String trimTrailingSlash(String value) {
        String trimmed = value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private record OutputMedia(String filename, String subfolder, String type) {
    }
}
