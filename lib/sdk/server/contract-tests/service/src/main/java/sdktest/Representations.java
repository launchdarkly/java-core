package sdktest;

import com.google.gson.annotations.SerializedName;
import com.launchdarkly.sdk.EvaluationReason;
import com.launchdarkly.sdk.EvaluationDetail;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.LDValue;

import java.net.URI;
import java.util.List;
import java.util.Map;

public abstract class Representations {
  public static class Status {
    String name;
    String[] capabilities;
    String clientVersion;
  }

  public static class CreateInstanceParams {
    SdkConfigParams configuration;
    String tag; 
  }
  
  public static class SdkConfigParams {
    String credential;
    Long startWaitTimeMs;
    boolean initCanFail;
    SdkConfigStreamParams streaming;
    SdkConfigPollingParams polling;
    SdkConfigEventParams events;
    SdkConfigBigSegmentsParams bigSegments;
    SdkConfigTagParams tags;
    SdkConfigWrapperParams wrapper;
    SdkConfigProxyParams proxy;
    SdkConfigServiceEndpointParams serviceEndpoints;
    SdkConfigHookParams hooks;
    SdkConfigPersistentDataStoreParams persistentDataStore;
    SdkConfigDataSystemParams dataSystem;
    SdkConfigOverridesParams overrides;
  }

  /**
   * Configuration for the SDK's file-based flag overrides (the "flag-overrides" capability).
   */
  public static class SdkConfigOverridesParams {
    /** Absolute paths of the override files, in precedence order. */
    String[] filePaths;
    /** "fail" (the default) or "ignore". */
    String duplicateKeysHandling;
    /** "polling" or "watching"; null means the SDK default. */
    String changeDetection;
    /** The polling interval in milliseconds; the SDK may raise it to its minimum. */
    Long pollIntervalMs;
  }
  
  public static class SdkConfigStreamParams {
    URI baseUri;
    long initialRetryDelayMs;
    String filter;
  }
  
  public static class SdkConfigEventParams {
    URI baseUri;
    boolean allAttributesPrivate;
    int capacity;
    boolean enableDiagnostics;
    boolean enableGzip;
    String[] globalPrivateAttributes;
    Long flushIntervalMs;
  }
  
  public static class SdkConfigBigSegmentsParams {
    URI callbackUri;
    Integer userCacheSize;
    Long userCacheTimeMs;
    Long statusPollIntervalMs;
    Long staleAfterMs;
  }

  public static class SdkConfigTagParams {
    String applicationId;
    String applicationVersion;
  }

  public static class SdkConfigWrapperParams {
    String name;
    String version;
  }

  public static class SdkConfigProxyParams {
    String httpProxy;
  }

  public static class SdkConfigServiceEndpointParams {
    String streaming;
    String polling;
    String events;
  }

  public static class SdkConfigHookParams {
    List<HookConfig> hooks;
  }

  /**
   * Constants for store mode values.
   */
  public static class StoreMode {
    /**
     * Read-only mode - the data system will only read from the persistent store.
     */
    public static final int READ = 0;

    /**
     * Read-write mode - the data system can read from, and write to, the persistent store.
     */
    public static final int READ_WRITE = 1;
  }

  /**
   * Constants for persistent store type values.
   */
  public static class PersistentStoreType {
    /**
     * Redis persistent store type.
     */
    public static final String REDIS = "redis";

    /**
     * DynamoDB persistent store type.
     */
    public static final String DYNAMODB = "dynamodb";

    /**
     * Consul persistent store type.
     */
    public static final String CONSUL = "consul";
  }

  /**
   * Constants for persistent cache mode values.
   */
  public static class PersistentCacheMode {
    /**
     * Cache disabled mode.
     */
    public static final String OFF = "off";

    /**
     * Time-to-live cache mode with a specified TTL.
     */
    public static final String TTL = "ttl";

    /**
     * Infinite cache mode - cache forever.
     */
    public static final String INFINITE = "infinite";
  }

  public static class SdkConfigDataSystemParams {
    SdkConfigDataStoreParams store;
    Integer storeMode;
    SdkConfigDataInitializerParams[] initializers;
    /** List of synchronizers (matches servicedef DataSystem.Synchronizers). */
    SdkConfigSynchronizerParams[] synchronizers;
    /**
     * Configuration for the FDv1 fallback synchronizer engaged in response to a
     * server-directed FDv1 Fallback Directive. Distinct from the FDv2 synchronizer chain
     * above; matches servicedef DataSystem.FDv1Fallback.
     */
    SdkConfigPollingParams fdv1Fallback;
    String payloadFilter;
  }

  public static class SdkConfigDataStoreParams {
    SdkConfigPersistentDataStoreParams persistentDataStore;
  }

  public static class SdkConfigPersistentDataStoreParams {
    SdkConfigPersistentStoreParams store;
    SdkConfigPersistentCacheParams cache;
  }

  public static class SdkConfigPersistentStoreParams {
    String type;
    String prefix;
    String dsn;
  }

  public static class SdkConfigPersistentCacheParams {
    String mode;
    Integer ttl;
  }

  public static class SdkConfigDataInitializerParams {
    SdkConfigPollingParams polling;
  }

  public static class SdkConfigSynchronizerParams {
    SdkConfigStreamingParams streaming;
    SdkConfigPollingParams polling;
  }

  public static class SdkConfigPollingParams {
    URI baseUri;
    Long pollIntervalMs;
    String filter;
  }

  public static class SdkConfigStreamingParams {
    URI baseUri;
    Long initialRetryDelayMs;
  }

  public static class HookConfig {
    String name;
    URI callbackUri;
    HookData data;
    HookErrors errors;
  }

  public static class HookData {
    Map<String, Object> beforeEvaluation;
    Map<String, Object> afterEvaluation;
  }

  public static class HookErrors {
    String beforeEvaluation;
    String afterEvaluation;
  }

  public static class CommandParams {
    String command;
    EvaluateFlagParams evaluate;
    EvaluateAllFlagsParams evaluateAll;
    IdentifyEventParams identifyEvent;
    CustomEventParams customEvent;
    ContextBuildParams contextBuild;
    ContextConvertParams contextConvert;
    ContextComparisonPairParams contextComparison;
    SecureModeHashParams secureModeHash;

    MigrationVariationParams migrationVariation;

    MigrationOperationParams migrationOperation;

    RegisterFlagChangeListenerParams registerFlagChangeListener;
    RegisterFlagValueChangeListenerParams registerFlagValueChangeListener;
    UnregisterListenerParams unregisterListener;
  }

  public static class RegisterFlagChangeListenerParams {
    String listenerId;
    URI callbackUri;
  }

  public static class RegisterFlagValueChangeListenerParams {
    String listenerId;
    String flagKey;
    LDContext context;
    LDValue defaultValue;
    URI callbackUri;
  }

  public static class UnregisterListenerParams {
    String listenerId;
  }

  // Posted to a listener's callback URI when a general flag change listener fires.
  public static class FlagChangeNotification {
    String listenerId;
    String flagKey;
  }

  // Posted to a listener's callback URI when a flag value change listener fires.
  public static class FlagValueChangeNotification {
    String listenerId;
    String flagKey;
    LDValue oldValue;
    LDValue newValue;
  }

  public static class EvaluateFlagParams {
    String flagKey;
    LDContext context;
    String valueType;
    LDValue value;
    LDValue defaultValue;
    boolean detail;
  }

  public static class EvaluateFlagResponse {
    LDValue value;
    Integer variationIndex;
    EvaluationReason reason;
  }

  public static class EvaluateAllFlagsParams {
    LDContext context;
    boolean clientSideOnly;
    boolean detailsOnlyForTrackedFlags;
    boolean withReasons;
  }

  public static class EvaluateAllFlagsResponse {
    LDValue state;
  }

  public static class EvaluationHookCallbackParams {
    EvaluationSeriesContextParam evaluationSeriesContext;
    Map<String, Object> evaluationSeriesData;
    EvaluationDetail<LDValue> evaluationDetail;
    String stage;
  }

  public static class EvaluationSeriesContextParam {
    String flagKey;
    LDContext context;
    LDValue defaultValue;
    String method;
    String environmentId;
  }

  public static class IdentifyEventParams {
    LDContext context;
  }

  public static class CustomEventParams {
    String eventKey;
    LDContext context;
    LDValue data;
    boolean omitNullData;
    Double metricValue;
  }
  
  public static class GetBigSegmentsStoreStatusResponse {
    boolean available;
    boolean stale;
  }

  public static class ContextBuildParams {
    ContextBuildSingleParams single;
    ContextBuildSingleParams[] multi;
  }

  public static class ContextBuildSingleParams {
    public String kind;
    public String key;
    public String name;
    public Boolean anonymous;
    @SerializedName("private") public String[] privateAttrs;
    public Map<String, LDValue> custom;
  }
  
  public static class ContextBuildResponse {
    String output;
    String error;
  }
  
  public static class ContextConvertParams {
    String input;
  }

  public static class ContextComparisonPairParams {
    ContextComparisonParams context1;
    ContextComparisonParams context2;
  }

  public static class ContextComparisonParams {
    ContextComparisonSingleParams single;
    ContextComparisonSingleParams[] multi;
  }

  public static class ContextComparisonSingleParams {
    String kind;
    String key;
    AttributeDefinition[] attributes;
    PrivateAttribute[] privateAttributes;
  }

  public static class AttributeDefinition {
    String name;
    LDValue value;
  }

  public static class PrivateAttribute {
    String value;
    boolean literal;
  }

  public static class ContextComparisonResponse {
    boolean equals;
  }
  
  public static class SecureModeHashParams {
    LDContext context;
  }
  
  public static class SecureModeHashResponse {
    String result;
  }

  public static class MigrationVariationParams {
    String key;
    LDContext context;
    String defaultStage;
  }

  public static class MigrationVariationResponse {
    String result;
  }

  public static class MigrationOperationParams {
    String operation;
    LDContext context;
    String key;
    String defaultStage;
    String payload;
    String readExecutionOrder;
    boolean trackConsistency;
    boolean trackLatency;
    boolean trackErrors;
    String oldEndpoint;
    String newEndpoint;
  }

  public static class MigrationOperationResponse {
    String result;
    String error;
  }
}
