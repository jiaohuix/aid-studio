-- v3.0.5：对齐 Agnes Video 2.5 官方文档（2026-12）
-- 官方：POST /v1/videos，size 支持 720P / 1080P / 1K / 2K，4-12 秒；
-- 参考媒体上限：图片 8 张、视频 1 个、音频 3 段。
-- 文档：https://wiki.agnes-ai.com/zh-Hans/docs/agnes-video-25
-- 说明：仅更新内置 agnes-video-2.5 模型及其协议/能力绑定，重复执行不产生新变更。
SET NAMES utf8mb4 COLLATE utf8mb4_general_ci;

SET @agnes25_capability := '{"requiresConfiguredBilling":true,"strictSceneRules":true,"sizeOptions":["720P","1080P","1K","2K"],"defaultSize":"720P","durationOptions":[4,5,6,7,8,9,10,11,12],"defaultDurationSeconds":5,"aspectRatioOptions":["21:9","16:9","4:3","1:1","3:4","9:16"],"defaultAspectRatio":"16:9","supportsAudio":true,"defaultAudio":true,"minReferenceImages":0,"maxReferenceImages":8,"supportsVideoInput":true,"minReferenceVideos":0,"maxReferenceVideos":1,"supportsReferenceAudio":true,"minReferenceAudios":0,"maxReferenceAudios":3,"referenceAudioFormats":["*"],"referenceAudioMinDurationSeconds":2,"referenceAudioMaxDurationSeconds":12,"referenceAudioMaxTotalDurationSeconds":12,"sceneRules":{"textToVideo":{"allowedInputs":["text"],"supportsDuration":true,"supportsSizePreset":true,"supportsAspectRatio":true},"imageToVideo":{"requiredAnyOf":["firstFrame","lastFrame"],"allowedInputs":["text","firstFrame","lastFrame"],"supportsDuration":true,"supportsSizePreset":true,"supportsAspectRatio":true},"startEndToVideo":{"requiredAnyOf":["firstFrame","lastFrame"],"allowedInputs":["text","firstFrame","lastFrame"],"supportsDuration":true,"supportsSizePreset":true,"supportsAspectRatio":true},"referenceToVideo":{"requiredAnyOf":["image","video","audio"],"allowedInputs":["text","image","video","audio"],"supportsDuration":true,"supportsSizePreset":true,"supportsAspectRatio":true}},"referenceImageMaxFileSizeMb":15,"referenceImageMinDimensionPixels":256,"referenceImageMaxDimensionPixels":5760,"referenceVideoMaxFileSizeMb":50,"referenceVideoMinDurationSeconds":2,"referenceVideoMaxDurationSeconds":12,"referenceVideoMinFps":24,"referenceVideoMaxFps":60,"referenceAudioMaxFileSizeMb":15}';
SET @agnes25_billing_rule := '{"mode":"SKU","meterType":"PER_SECOND","chargeType":"VIDEO","preHold":true,"matchStrategy":"FIRST_HIT","params":[{"code":"resolution","name":"分辨率","type":"ENUM","options":["720P","1080P","1K","2K"],"required":true},{"code":"duration","name":"输出时长","type":"NUMBER","unit":"秒","required":true},{"code":"referenceImageCount","name":"输入图片数","type":"INT","required":false}],"skus":[{"skuCode":"AGNES_VIDEO25_720P","skuName":"Agnes Video 2.5 720P","priority":10,"enabled":true,"match":{"resolution":"720P"},"price":0.875,"pricePerSecond":0.175,"inputPricing":{"image":{"unitPrice":0.035,"freeCount":5}}},{"skuCode":"AGNES_VIDEO25_1080P","skuName":"Agnes Video 2.5 1080P","priority":20,"enabled":true,"match":{"resolution":"1080P"},"price":1.4,"pricePerSecond":0.28,"inputPricing":{"image":{"unitPrice":0.035,"freeCount":5}}},{"skuCode":"AGNES_VIDEO25_1K","skuName":"Agnes Video 2.5 1K","priority":25,"enabled":true,"match":{"resolution":"1K"},"price":1.4,"pricePerSecond":0.28,"inputPricing":{"image":{"unitPrice":0.035,"freeCount":5}}},{"skuCode":"AGNES_VIDEO25_2K","skuName":"Agnes Video 2.5 2K","priority":30,"enabled":true,"match":{"resolution":"2K"},"price":1.925,"pricePerSecond":0.385,"inputPricing":{"image":{"unitPrice":0.035,"freeCount":5}}},{"skuCode":"AGNES_VIDEO25_FALLBACK","skuName":"Agnes Video 2.5 兜底","priority":999,"enabled":true,"match":{},"price":1.925,"pricePerSecond":0.385,"inputPricing":{"image":{"unitPrice":0.035,"freeCount":5}}}],"settleRule":{"settleMode":"REFUND_ONLY","usageSource":"PROVIDER_USAGE","allowRefund":true,"allowExtraCharge":false}}';
SET @agnes25_cap_patch := '{"sizeOptions":["720P","1080P","1K","2K"],"defaultSize":"720P","minReferenceImages":0,"maxReferenceImages":8,"referenceImageMaxFileSizeMb":15,"referenceImageMinDimensionPixels":256,"referenceImageMaxDimensionPixels":5760,"minReferenceVideos":0,"maxReferenceVideos":1,"referenceVideoMaxFileSizeMb":50,"referenceVideoMinDurationSeconds":2,"referenceVideoMaxDurationSeconds":12,"referenceVideoMinFps":24,"referenceVideoMaxFps":60,"minReferenceAudios":0,"maxReferenceAudios":3,"referenceAudioMinDurationSeconds":2,"referenceAudioMaxDurationSeconds":12,"referenceAudioMaxTotalDurationSeconds":12,"referenceAudioMaxFileSizeMb":15}';

START TRANSACTION;

UPDATE `aid_ai_model`
SET `billing_version` = CASE
        WHEN `capability_json` <> @agnes25_capability OR `billing_rule_json` <> @agnes25_billing_rule
        THEN `billing_version` + 1 ELSE `billing_version` END,
    `capability_json` = @agnes25_capability,
    `billing_rule_json` = @agnes25_billing_rule,
    `update_time` = NOW(),
    `update_by` = 'system'
WHERE `model_code` = 'agnes-video-2.5' AND `del_flag` = '0'
  AND (`capability_json` <> @agnes25_capability OR `billing_rule_json` <> @agnes25_billing_rule);

UPDATE `aid_ai_model_protocol_binding` b
JOIN `aid_ai_model` m ON m.`id` = b.`model_id`
SET b.`definition_json` = JSON_MERGE_PATCH(b.`definition_json`,
        CONCAT('{"billingRule":', @agnes25_billing_rule, ',"capability":', @agnes25_cap_patch, '}')),
    b.`update_time` = NOW(),
    b.`update_by` = 'system'
WHERE m.`model_code` = 'agnes-video-2.5' AND m.`del_flag` = '0'
  AND (
    JSON_EXTRACT(b.`definition_json`, '$.capability.sizeOptions') IS NULL
    OR JSON_EXTRACT(b.`definition_json`, '$.capability.sizeOptions') <> JSON_ARRAY('720P','1080P','1K','2K')
    OR JSON_EXTRACT(b.`definition_json`, '$.billingRule.params[0].options') IS NULL
    OR JSON_EXTRACT(b.`definition_json`, '$.billingRule.params[0].options') <> JSON_ARRAY('720P','1080P','1K','2K')
    OR JSON_SEARCH(b.`definition_json`, 'one', 'AGNES_VIDEO25_960P') IS NOT NULL
  );

UPDATE `aid_ai_model_capability` c
JOIN `aid_ai_model` m ON m.`id` = c.`model_id`
SET c.`definition_json` = REPLACE(c.`definition_json`,
        '"choices":["720P","960P","2K"]', '"choices":["720P","1080P","1K","2K"]'),
    c.`update_time` = NOW(),
    c.`update_by` = 'system'
WHERE m.`model_code` = 'agnes-video-2.5' AND m.`del_flag` = '0'
  AND c.`definition_json` LIKE '%"choices":["720P","960P","2K"]%';

COMMIT;
