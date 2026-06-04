package com.agent4j.bilibili.service;

import com.agent4j.bilibili.config.AppProperties;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Logger;
import org.springframework.stereotype.Service;

/**
 * 可观测性服务。
 * 提供 LangSmith 追踪集成，支持环境变量配置和降级策略。
 * LangSmith 不可用时所有操作为空操作。
 */
@Service
public class ObservabilityService {

    private static final Logger logger = Logger.getLogger("agent4j.observability");

    private final AppProperties properties;
    private final boolean available;

    public ObservabilityService(AppProperties properties) {
        this.properties = properties;
        this.available = checkAvailability();
        if (properties.isLangsmithTracing() && available) {
            configureLangSmith();
        }
    }

    /**
     * 判断 LangSmith SDK 是否可用。
     *
     * @return 是否可用
     */
    public boolean isAvailable() {
        return available;
    }

    /**
     * 判断 LangSmith 追踪是否启用。
     *
     * @return 是否启用
     */
    public boolean isEnabled() {
        return properties.isLangsmithTracing() && available;
    }

    /**
     * 配置 LangSmith 环境变量。
     */
    public void configureLangSmith() {
        setEnv("LANGCHAIN_TRACING_V2", "true");
        setEnv("LANGSMITH_TRACING", "true");
        String project = properties.getLangsmithProject();
        if (project == null || project.isBlank()) {
            project = "bilibili-agent4j";
        }
        setEnv("LANGSMITH_PROJECT", project);
        setEnv("LANGCHAIN_PROJECT", project);
        setEnv("LANGCHAIN_CALLBACKS_BACKGROUND", "true");

        String apiKey = properties.getLangsmithApiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            setEnv("LANGSMITH_API_KEY", apiKey);
        }
        String endpoint = properties.getLangsmithEndpoint();
        if (endpoint != null && !endpoint.isBlank()) {
            setEnv("LANGSMITH_ENDPOINT", endpoint);
        }
        logger.info("LangSmith tracing configured: project=" + project);
    }

    /**
     * 获取当前追踪配置信息。
     *
     * @return 配置信息
     */
    public Map<String, Object> traceConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("enabled", isEnabled());
        config.put("available", available);
        config.put("project", properties.getLangsmithProject());
        config.put("endpoint", properties.getLangsmithEndpoint());
        config.put("has_api_key", properties.getLangsmithApiKey() != null && !properties.getLangsmithApiKey().isBlank());
        return config;
    }

    private boolean checkAvailability() {
        try {
            Class.forName("langsmith.Client");
            return true;
        } catch (ClassNotFoundException exception) {
            logger.fine("LangSmith SDK not available on classpath");
            return false;
        }
    }

    private void setEnv(String key, String value) {
        try {
            System.setProperty(key, value);
        } catch (Exception exception) {
            logger.fine("Failed to set env: " + key);
        }
    }
}
