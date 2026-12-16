package com.aid.media.provider.impl;

import cn.hutool.core.util.StrUtil;
import com.aid.common.exception.ServiceException;
import com.aid.common.oss.entity.UploadResult;
import com.aid.common.oss.factory.OssFactory;
import com.aid.common.utils.ProviderEndpointUtils;
import com.aid.domain.vo.AiModelConfigVo;
import com.aid.media.dto.MediaImageGenerateRequest;
import com.aid.media.provider.ImageEditAssetSupport;
import com.aid.media.provider.ImageProviderClient;
import com.aid.media.provider.ProviderSubmissionFailures;
import com.aid.media.provider.ProviderResponseHelper;
import com.aid.media.provider.ProviderSubmitResult;
import com.aid.media.provider.ProviderTaskResult;
import com.aid.media.provider.ReferenceImageLimiter;
import com.aid.media.provider.SubmitTimeoutResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 本地 Qwen-Image（stable-diffusion.cpp sd-server）原生异步图片协议适配。
 *
 * <p>使用原生 {@code POST /sdcpp/v1/img_gen} → {@code GET /sdcpp/v1/jobs/{id}}，
 * 因为该模型必须显式携带 8 步 Turbo 采样参数（{@code sample_params}），并支持
 * {@code ref_images} 多参考图；而 sd-server 的 OpenAI 兼容入口会忽略这些字段、
 * 退回默认 20 步采样。本适配器只做协议转发与结果落库，不改变统一任务/计费/轮询编排。</p>
 */
@Slf4j
@Component
public class QwenImageProviderClient implements ImageProviderClient {

    public static final String PROTOCOL = "qwen-image";
    public static final String PROVIDER_CODE = "local-qwen";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(15))
            .build();
    private static final String DEFAULT_API_SUFFIX = "/sdcpp/v1/img_gen";
    private static final String DEFAULT_QUERY_SUFFIX = "/sdcpp/v1/jobs/%s";
    private static final int SUBMIT_TIMEOUT_MS = 60_000;
    private static final int QUERY_TIMEOUT_MS = 30_000;
    private static final int MAX_GENERATED_IMAGES = 8;
    private static final int MIN_SIDE = 64;
    private static final int MAX_SIDE = 4096;

    /** Qwen-Image-2.1-Turbo 8 步采样：移位后的 sigma 表与 cfg=1.0 是画质前提。 */
    private static final List<Double> TURBO_SIGMAS = List.of(
            1.0, 0.978453, 0.95418, 0.926626, 0.89508, 0.845148, 0.704534, 0.414568, 0.0);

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
        // sd-server 的 ref_images 数量受上下文限制但未声明固定上限，能力配置可覆盖。
        return 4;
    }

    @Override
    public void validateRequest(AiModelConfigVo modelConfig, MediaImageGenerateRequest request) {
        validateRequest(modelConfig, request, false);
    }

    @Override
    public void validateRequest(AiModelConfigVo modelConfig, MediaImageGenerateRequest request, boolean planned) {
        if (modelConfig == null || StrUtil.isBlank(modelConfig.getBaseUrl())) {
            throw new ServiceException("Qwen 图片地址未配置");
        }
        validateBaseUrl(modelConfig.getBaseUrl());
        if (request == null) {
            throw new ServiceException("图片请求为空");
        }
        if (!planned && StrUtil.isBlank(request.getPrompt())) {
            throw new ServiceException("提示词不能为空");
        }
        String size = optionText(request, "size");
        if (StrUtil.isBlank(size)) {
            size = request.getSize();
        }
        String ratio = optionText(request, "aspect_ratio");
        if (StrUtil.isBlank(ratio)) {
            ratio = optionText(request, "aspectRatio");
        }
        if (!planned) {
            resolveDimensions(size, ratio);
            count(request);
        }
    }

    @Override
    public ProviderSubmitResult submit(AiModelConfigVo modelConfig, MediaImageGenerateRequest request) {
        validateRequest(modelConfig, request, false);
        int[] dimensions = resolveDimensions(requestSize(request), requestRatio(request));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prompt", request.getPrompt());
        body.put("negative_prompt", StrUtil.nullToEmpty(request.getNegativePrompt()));
        body.put("width", dimensions[0]);
        body.put("height", dimensions[1]);
        body.put("seed", seed(request));
        int count = count(request);
        body.put("batch_count", count);
        body.put("output_format", "png");
        body.put("sample_params", turboSampleParams());

        List<String> referenceImages = referenceImages(request, modelConfig);
        if (!referenceImages.isEmpty()) {
            List<String> encoded = new ArrayList<>(referenceImages.size());
            for (String source : referenceImages) {
                byte[] bytes = ImageEditAssetSupport.readRequestReference(request, source, "参考图").bytes();
                encoded.add(Base64.getEncoder().encodeToString(bytes));
            }
            body.put("ref_images", encoded);
        }

        String url;
        try {
            url = ProviderEndpointUtils.buildSubmitUrl(modelConfig.getBaseUrl(),
                    StrUtil.blankToDefault(modelConfig.getApiSuffix(), DEFAULT_API_SUFFIX));
        } catch (IllegalArgumentException invalid) {
            throw ProviderSubmissionFailures.notSent("Qwen 图片地址无效");
        }
        String json;
        try {
            json = MAPPER.writeValueAsString(
                    com.aid.model.definition.ModelConfiguredRequestBody.apply(modelConfig, body, request));
        } catch (Exception ex) {
            return ProviderSubmissionFailures.localPreparationFailure(ex);
        }
        int timeout = SubmitTimeoutResolver.resolveMs(modelConfig, SUBMIT_TIMEOUT_MS);
        HttpReply reply;
        try {
            reply = send("POST", url, json, modelConfig, timeout, "application/json");
        } catch (Exception ex) {
            log.warn("Qwen image submit outcome unknown, model={}, errorType={}",
                    modelConfig.getModelCode(), ex.getClass().getSimpleName());
            return ProviderSubmissionFailures.unknownResponse("Qwen 图片提交结果未知");
        }
        if (!isSuccess(reply.status())) {
            return ProviderSubmissionFailures.httpResponse(reply.status(), reply.body(), modelConfig.getModelCode());
        }
        JsonNode root = readTree(reply.body());
        String error = errorText(root);
        String jobId = ProviderResponseHelper.readText(root, "id", "job_id", "data.id", "data.job_id");
        if (StrUtil.isBlank(jobId)) {
            if (StrUtil.isNotBlank(error)) {
                return ProviderSubmissionFailures.reportedFailure(error, modelConfig.getModelCode());
            }
            return ProviderSubmissionFailures.unknownResponse("Qwen 图片未返回任务 ID");
        }
        log.info("Qwen image submitted, model={}, jobId={}, size={}x{}, batch={}, refs={}",
                modelConfig.getModelCode(), jobId, dimensions[0], dimensions[1], count, referenceImages.size());
        return ProviderSubmitResult.builder()
                .providerTaskId(jobId)
                .rawResponse("{\"id\":\"" + jobId + "\"}")
                .build();
    }

    @Override
    public ProviderTaskResult query(AiModelConfigVo modelConfig, String providerTaskId) {
        if (modelConfig == null || StrUtil.isBlank(modelConfig.getBaseUrl())) {
            return queryAnomaly("Qwen 图片地址未配置", null);
        }
        if (StrUtil.isBlank(providerTaskId)) {
            return queryAnomaly("任务编号为空", null);
        }
        String url;
        try {
            url = ProviderEndpointUtils.buildTaskQueryUrl(modelConfig.getBaseUrl(),
                    StrUtil.blankToDefault(modelConfig.getTaskQuerySuffix(), DEFAULT_QUERY_SUFFIX),
                    providerTaskId);
        } catch (Exception invalid) {
            return queryAnomaly("查询地址无效", null);
        }
        HttpReply reply;
        try {
            reply = send("GET", url, null, modelConfig, QUERY_TIMEOUT_MS, null);
        } catch (Exception ex) {
            log.warn("Qwen image query unavailable, jobId={}, errorType={}",
                    providerTaskId, ex.getClass().getSimpleName());
            return queryAnomaly("上游查询暂不可用", null);
        }
        if (!isSuccess(reply.status())) {
            log.warn("Qwen image query failed, jobId={}, httpStatus={}", providerTaskId, reply.status());
            return queryAnomaly("上游查询暂不可用", null);
        }
        JsonNode root = readTree(reply.body());
        if (root == null) {
            return queryAnomaly("上游查询响应无法解析", null);
        }
        String providerStatus = ProviderResponseHelper.readText(root, "status", "data.status");
        String status = StrUtil.nullToEmpty(providerStatus).trim().toLowerCase(Locale.ROOT);
        if (Set.of("queued", "pending", "generating", "in_progress", "running").contains(status)) {
            return ProviderTaskResult.builder()
                    .status("PROCESSING")
                    .providerStatus(providerStatus)
                    .querySuccessful(Boolean.TRUE)
                    .terminalConfirmed(Boolean.FALSE)
                    .build();
        }
        if (Set.of("failed", "cancelled", "canceled").contains(status)) {
            String message = errorText(root);
            return ProviderTaskResult.builder()
                    .status("FAILED")
                    .providerStatus(providerStatus)
                    .errorMessage("上游任务执行失败")
                    .rawErrorMessage(message == null ? null : com.aid.media.provider.ProviderErrorSanitizer
                            .safeMessage(message, "上游任务执行失败"))
                    .querySuccessful(Boolean.TRUE)
                    .terminalConfirmed(Boolean.TRUE)
                    .rawResponse("{\"status\":\"" + status + "\"}")
                    .build();
        }
        if (!"completed".equals(status)) {
            return queryAnomaly("上游返回未知状态", providerStatus);
        }

        JsonNode images = ProviderResponseHelper.nodeByPath(root, "result.images");
        if (images == null || !images.isArray() || images.isEmpty()) {
            return queryAnomaly("上游成功但未返回图片", providerStatus);
        }
        String format = StrUtil.blankToDefault(
                ProviderResponseHelper.readText(root, "result.output_format", "output_format"), "png")
                .toLowerCase(Locale.ROOT);
        String suffix = switch (format) {
            case "jpeg", "jpg" -> ".jpg";
            case "webp" -> ".webp";
            default -> ".png";
        };
        String mime = switch (format) {
            case "jpeg", "jpg" -> "image/jpeg";
            case "webp" -> "image/webp";
            default -> "image/png";
        };
        List<String> urls = new ArrayList<>();
        for (JsonNode image : images) {
            String b64 = image.path("b64_json").asText(null);
            if (StrUtil.isBlank(b64)) {
                continue;
            }
            int comma = b64.indexOf(',');
            if (b64.startsWith("data:") && comma > 0) {
                b64 = b64.substring(comma + 1);
            }
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(b64);
            } catch (IllegalArgumentException invalid) {
                return queryAnomaly("上游图片数据无效", providerStatus);
            }
            if (bytes.length == 0) {
                continue;
            }
            try {
                UploadResult uploaded = OssFactory.instance().uploadSuffix(bytes, suffix, mime);
                if (uploaded == null || StrUtil.isBlank(uploaded.getUrl())) {
                    return persistPending(providerStatus);
                }
                urls.add(uploaded.getUrl());
            } catch (Exception ex) {
                log.warn("Qwen image persist pending, jobId={}, errorType={}",
                        providerTaskId, ex.getClass().getSimpleName());
                return persistPending(providerStatus);
            }
        }
        if (urls.isEmpty()) {
            return queryAnomaly("上游成功但未返回有效图片", providerStatus);
        }
        return ProviderTaskResult.builder()
                .status("SUCCEEDED")
                .providerStatus(providerStatus)
                .resultUrl(urls.get(0))
                .resultUrls(urls)
                .resultCount(urls.size())
                .querySuccessful(Boolean.TRUE)
                .terminalConfirmed(Boolean.TRUE)
                .rawResponse("{\"status\":\"completed\",\"images\":" + urls.size() + "}")
                .build();
    }

    private static ProviderTaskResult persistPending(String providerStatus) {
        return ProviderTaskResult.builder()
                .status("PROCESSING")
                .providerStatus(providerStatus)
                .errorMessage("图片产物保存待重试")
                .querySuccessful(Boolean.TRUE)
                .terminalConfirmed(Boolean.FALSE)
                .build();
    }

    private static ProviderTaskResult queryAnomaly(String message, String providerStatus) {
        return ProviderTaskResult.builder()
                .status("PROCESSING")
                .errorMessage(message)
                .providerStatus(providerStatus)
                .querySuccessful(Boolean.FALSE)
                .terminalConfirmed(Boolean.FALSE)
                .build();
    }

    private static List<String> referenceImages(MediaImageGenerateRequest request, AiModelConfigVo modelConfig) {
        LinkedHashSet<String> sources = new LinkedHashSet<>();
        addUrl(sources, request.getReferenceImageUrl());
        Map<String, Object> options = request.getOptions();
        if (options != null) {
            addUrls(sources, options.get("referenceImages"));
            addUrls(sources, options.get("images"));
        }
        return ReferenceImageLimiter.limit(new ArrayList<>(sources), modelConfig, 4, "Qwen Image");
    }

    private static void addUrls(Set<String> target, Object value) {
        if (value instanceof List<?> list) {
            list.forEach(item -> addUrl(target, item == null ? null : String.valueOf(item)));
        }
    }

    private static void addUrl(Set<String> target, String value) {
        String url = StrUtil.trimToNull(value);
        if (url != null) {
            target.add(url);
        }
    }

    private static Map<String, Object> turboSampleParams() {
        Map<String, Object> guidance = new LinkedHashMap<>();
        guidance.put("txt_cfg", 1.0);
        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("scheduler", "discrete");
        sample.put("sample_method", "euler");
        sample.put("sample_steps", 8);
        sample.put("custom_sigmas", TURBO_SIGMAS);
        sample.put("guidance", guidance);
        return sample;
    }

    private static int count(MediaImageGenerateRequest request) {
        int count = request == null || request.getExpectedImageCount() == null
                ? 1 : request.getExpectedImageCount();
        if (count < 1 || count > MAX_GENERATED_IMAGES) {
            throw new ServiceException("生成图片数量超限");
        }
        return count;
    }

    private static int seed(MediaImageGenerateRequest request) {
        Object raw = request.getOptions() == null ? null : request.getOptions().get("seed");
        if (raw == null || StrUtil.isBlank(String.valueOf(raw))) {
            return -1;
        }
        try {
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException invalid) {
            throw new ServiceException("随机种子无效");
        }
    }

    private static String requestSize(MediaImageGenerateRequest request) {
        String size = optionText(request, "size");
        return StrUtil.isNotBlank(size) ? size : request.getSize();
    }

    private static String requestRatio(MediaImageGenerateRequest request) {
        String ratio = optionText(request, "aspect_ratio");
        return StrUtil.isNotBlank(ratio) ? ratio : optionText(request, "aspectRatio");
    }

    private static String optionText(MediaImageGenerateRequest request, String key) {
        Object value = request.getOptions() == null ? null : request.getOptions().get(key);
        return value == null ? null : StrUtil.trimToNull(String.valueOf(value));
    }

    /**
     * 把 AID 的尺寸档位/像素尺寸与画幅比例解析为 sd-server 的 width/height。
     * 1K/2K/3K/4K 表示长边像素；有比例时按比例推导并取 16 的倍数。
     */
    static int[] resolveDimensions(String size, String ratio) {
        String trimmedSize = StrUtil.trimToNull(size);
        int base;
        int explicitWidth = 0;
        int explicitHeight = 0;
        if (trimmedSize == null) {
            base = 1024;
        } else {
            String[] parts = trimmedSize.split("[xX×*]");
            if (parts.length == 2) {
                try {
                    explicitWidth = Integer.parseInt(parts[0].trim());
                    explicitHeight = Integer.parseInt(parts[1].trim());
                } catch (NumberFormatException invalid) {
                    throw new ServiceException("图片尺寸无效");
                }
                if (explicitWidth <= 0 || explicitHeight <= 0) {
                    throw new ServiceException("图片尺寸无效");
                }
                base = Math.max(explicitWidth, explicitHeight);
            } else {
                String tier = trimmedSize.toUpperCase(Locale.ROOT);
                if (tier.length() == 2 && tier.endsWith("K") && Character.isDigit(tier.charAt(0))) {
                    base = (tier.charAt(0) - '0') * 1024;
                    if (base < 512 || base > MAX_SIDE) {
                        throw new ServiceException("图片尺寸无效");
                    }
                } else {
                    throw new ServiceException("图片尺寸无效");
                }
            }
        }
        String trimmedRatio = StrUtil.trimToNull(ratio);
        if (trimmedRatio != null) {
            String[] parts = trimmedRatio.split(":");
            if (parts.length != 2) {
                throw new ServiceException("图片比例无效");
            }
            double a;
            double b;
            try {
                a = Double.parseDouble(parts[0].trim());
                b = Double.parseDouble(parts[1].trim());
            } catch (NumberFormatException invalid) {
                throw new ServiceException("图片比例无效");
            }
            if (a <= 0 || b <= 0) {
                throw new ServiceException("图片比例无效");
            }
            int width;
            int height;
            if (a >= b) {
                width = base;
                height = roundToMultiple16(base * b / a);
            } else {
                height = base;
                width = roundToMultiple16(base * a / b);
            }
            return new int[]{width, height};
        }
        if (explicitWidth > 0) {
            return new int[]{roundToMultiple16(explicitWidth), roundToMultiple16(explicitHeight)};
        }
        return new int[]{roundToMultiple16(base), roundToMultiple16(base)};
    }

    private static int roundToMultiple16(double value) {
        int rounded = (int) Math.round(value / 16.0) * 16;
        return Math.max(MIN_SIDE, Math.min(MAX_SIDE, rounded));
    }

    private static void validateBaseUrl(String baseUrl) {
        try {
            URI uri = URI.create(baseUrl.trim());
            if (uri.getHost() == null || !("http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme()))) {
                throw new ServiceException("Qwen 图片地址无效");
            }
        } catch (IllegalArgumentException invalid) {
            throw new ServiceException("Qwen 图片地址无效");
        }
    }

    private static HttpReply send(String method, String url, String body, AiModelConfigVo config,
                                  int timeoutMs, String contentType) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMs));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        if (StrUtil.isNotBlank(config.getApiKey())) {
            String header = StrUtil.blankToDefault(config.getAuthHeader(), "Authorization");
            String prefix = config.getAuthPrefix() == null ? "Bearer " : config.getAuthPrefix();
            builder.header(header, prefix + config.getApiKey().trim());
        }
        if ("POST".equals(method)) {
            builder.POST(HttpRequest.BodyPublishers.ofString(StrUtil.nullToEmpty(body), StandardCharsets.UTF_8));
        } else {
            builder.GET();
        }
        HttpResponse<String> response = HTTP_CLIENT.send(builder.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new HttpReply(response.statusCode(), response.body());
    }

    private static boolean isSuccess(int status) {
        return status >= 200 && status < 300;
    }

    private static JsonNode readTree(String body) {
        if (StrUtil.isBlank(body)) {
            return null;
        }
        try {
            return MAPPER.readTree(body);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String errorText(JsonNode root) {
        if (root == null) {
            return null;
        }
        String message = ProviderResponseHelper.readText(root,
                "error.message", "message", "data.error.message", "error");
        return StrUtil.trimToNull(message);
    }

    private record HttpReply(int status, String body) {
    }
}
