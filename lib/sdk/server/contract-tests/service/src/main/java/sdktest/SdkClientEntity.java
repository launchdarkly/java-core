package sdktest;

import com.launchdarkly.sdk.AttributeRef;
import com.launchdarkly.sdk.ContextBuilder;
import com.launchdarkly.sdk.ContextMultiBuilder;
import com.launchdarkly.sdk.EvaluationDetail;
import com.launchdarkly.sdk.LDContext;
import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.sdk.json.JsonSerialization;
import com.launchdarkly.sdk.server.Components;
import com.launchdarkly.sdk.server.FeatureFlagsState;
import com.launchdarkly.sdk.server.FlagsStateOption;
import com.launchdarkly.sdk.server.LDClient;
import com.launchdarkly.sdk.server.LDConfig;
import com.launchdarkly.sdk.server.interfaces.ServiceEndpoints;
import com.launchdarkly.sdk.server.migrations.Migration;
import com.launchdarkly.sdk.server.migrations.MigrationBuilder;
import com.launchdarkly.sdk.server.migrations.MigrationExecution;
import com.launchdarkly.sdk.server.migrations.MigrationMethodResult;
import com.launchdarkly.sdk.server.migrations.MigrationSerialOrder;
import com.launchdarkly.sdk.server.MigrationStage;
import com.launchdarkly.sdk.server.MigrationVariation;
import com.launchdarkly.sdk.server.integrations.Hook;
import com.launchdarkly.sdk.server.integrations.ApplicationInfoBuilder;
import com.launchdarkly.sdk.server.integrations.BigSegmentsConfigurationBuilder;
import com.launchdarkly.sdk.server.integrations.EventProcessorBuilder;
import com.launchdarkly.sdk.server.integrations.HooksConfigurationBuilder;
import com.launchdarkly.sdk.server.integrations.HttpConfigurationBuilder;
import com.launchdarkly.sdk.server.integrations.ServiceEndpointsBuilder;
import com.launchdarkly.sdk.server.integrations.StreamingDataSourceBuilder;
import com.launchdarkly.sdk.server.integrations.PollingDataSourceBuilder;
import com.launchdarkly.sdk.server.integrations.DataSystemBuilder;
import com.launchdarkly.sdk.server.integrations.Consul;
import com.launchdarkly.sdk.server.integrations.ConsulDataStoreBuilder;
import com.launchdarkly.sdk.server.integrations.DynamoDb;
import com.launchdarkly.sdk.server.integrations.DynamoDbStoreBuilder;
import com.launchdarkly.sdk.server.integrations.PersistentDataStoreBuilder;
import com.launchdarkly.sdk.server.integrations.Redis;
import com.launchdarkly.sdk.server.integrations.RedisStoreBuilder;
import com.launchdarkly.sdk.server.subsystems.DataSystemConfiguration;
import com.launchdarkly.sdk.server.subsystems.PersistentDataStore;
import com.launchdarkly.sdk.server.DataSystemComponents;
import com.launchdarkly.sdk.server.integrations.FDv2PollingInitializerBuilder;
import com.launchdarkly.sdk.server.integrations.FDv2PollingSynchronizerBuilder;
import com.launchdarkly.sdk.server.integrations.FDv2StreamingSynchronizerBuilder;
import com.launchdarkly.sdk.server.integrations.FileData;
import com.launchdarkly.sdk.server.integrations.FileOverrideSourceBuilder;
import com.launchdarkly.sdk.server.integrations.FileOverrides;
import com.launchdarkly.sdk.server.interfaces.BigSegmentStoreStatusProvider;
import com.launchdarkly.sdk.server.subsystems.DataSourceBuilder;
import com.launchdarkly.sdk.server.datasources.Initializer;
import com.launchdarkly.sdk.server.datasources.Synchronizer;
import com.launchdarkly.sdk.server.subsystems.DataSystemConfiguration;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;

import java.net.MalformedURLException;
import java.net.URL;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import sdktest.Representations.AttributeDefinition;
import sdktest.Representations.CommandParams;
import sdktest.Representations.ContextBuildParams;
import sdktest.Representations.ContextBuildResponse;
import sdktest.Representations.ContextBuildSingleParams;
import sdktest.Representations.ContextComparisonPairParams;
import sdktest.Representations.ContextComparisonParams;
import sdktest.Representations.ContextComparisonResponse;
import sdktest.Representations.ContextComparisonSingleParams;
import sdktest.Representations.ContextConvertParams;
import sdktest.Representations.CreateInstanceParams;
import sdktest.Representations.CustomEventParams;
import sdktest.Representations.EvaluateAllFlagsParams;
import sdktest.Representations.EvaluateAllFlagsResponse;
import sdktest.Representations.EvaluateFlagParams;
import sdktest.Representations.EvaluateFlagResponse;
import sdktest.Representations.GetBigSegmentsStoreStatusResponse;
import sdktest.Representations.IdentifyEventParams;
import sdktest.Representations.PrivateAttribute;
import sdktest.Representations.RegisterFlagChangeListenerParams;
import sdktest.Representations.RegisterFlagValueChangeListenerParams;
import sdktest.Representations.UnregisterListenerParams;
import sdktest.Representations.HookConfig;
import sdktest.Representations.SdkConfigHookParams;
import sdktest.Representations.PersistentCacheMode;
import sdktest.Representations.PersistentStoreType;
import sdktest.Representations.SdkConfigParams;
import sdktest.Representations.SdkConfigPersistentDataStoreParams;
import sdktest.Representations.SdkConfigPersistentStoreParams;
import sdktest.Representations.StoreMode;
import sdktest.Representations.SdkConfigDataSystemParams;
import sdktest.Representations.SdkConfigDataInitializerParams;
import sdktest.Representations.SdkConfigOverridesParams;
import sdktest.Representations.SdkConfigSynchronizerParams;
import sdktest.Representations.SdkConfigPollingParams;
import sdktest.Representations.SdkConfigStreamingParams;
import sdktest.Representations.SecureModeHashParams;
import sdktest.Representations.SecureModeHashResponse;

public class SdkClientEntity {
  private final LDClient client;
  private final ListenerRegistry listeners;
  final Logger logger;

  public SdkClientEntity(TestService owner, CreateInstanceParams params) {
    this.logger = LoggerFactory.getLogger(params.tag);
    logger.info("Starting SDK client");

    LDConfig config = buildSdkConfig(params.configuration, params.tag);
    this.client = new LDClient(params.configuration.credential, config);
    this.listeners = new ListenerRegistry(client.getFlagTracker(), logger);
    if (!client.isInitialized() && !params.configuration.initCanFail) {
      throw new RuntimeException("client initialization failed or timed out");
    }
  }

  public Object doCommand(CommandParams params) throws TestService.BadRequestException {
    logger.info("Test harness sent command: {}", TestService.gson.toJson(params));
    switch (params.command) {
    case "evaluate":
      return doEvaluateFlag(params.evaluate);
    case "evaluateAll":
      return doEvaluateAll(params.evaluateAll);
    case "identifyEvent":
      doIdentifyEvent(params.identifyEvent);
      return null;
    case "customEvent":
      doCustomEvent(params.customEvent);
      return null;
    case "flushEvents":
      client.flush();
      return null;
    case "getBigSegmentStoreStatus":
      BigSegmentStoreStatusProvider.Status status = client.getBigSegmentStoreStatusProvider().getStatus();
      GetBigSegmentsStoreStatusResponse resp = new GetBigSegmentsStoreStatusResponse();
      resp.available = status.isAvailable();
      resp.stale = status.isStale();
      return resp;
    case "contextBuild":
      return doContextBuild(params.contextBuild);
    case "contextConvert":
      return doContextConvert(params.contextConvert);
    case "contextComparison":
      return doContextComparison(params.contextComparison);
    case "secureModeHash":
      return doSecureModeHash(params.secureModeHash);
    case "migrationVariation":
      Representations.MigrationVariationParams mvp = params.migrationVariation;
      if(!MigrationStage.isStage(mvp.defaultStage)) {
        logger.error("The default state for a migration variation was not valid. Received: {}", mvp.defaultStage);
      }
      MigrationVariation variation = client.migrationVariation(mvp.key, mvp.context,
        MigrationStage.of(mvp.defaultStage, MigrationStage.OFF));
      Representations.MigrationVariationResponse res = new Representations.MigrationVariationResponse();
      res.result = variation.getStage().toString();
      return res;
    case "migrationOperation":
      return doMigrationOperation(params.migrationOperation);
    case "registerFlagChangeListener":
      RegisterFlagChangeListenerParams rfcl = params.registerFlagChangeListener;
      listeners.registerFlagChangeListener(rfcl.listenerId, rfcl.callbackUri);
      return null;
    case "registerFlagValueChangeListener":
      RegisterFlagValueChangeListenerParams rfvcl = params.registerFlagValueChangeListener;
      listeners.registerFlagValueChangeListener(rfvcl.listenerId, rfvcl.flagKey, rfvcl.context, rfvcl.callbackUri);
      return null;
    case "unregisterListener":
      UnregisterListenerParams ul = params.unregisterListener;
      if (!listeners.unregister(ul.listenerId)) {
        throw new TestService.BadRequestException("no listener with id " + ul.listenerId);
      }
      return null;
    default:
      throw new TestService.BadRequestException("unknown command: " + params.command);
    }
  }

  private EvaluateFlagResponse doEvaluateFlag(EvaluateFlagParams params) {
    EvaluateFlagResponse resp = new EvaluateFlagResponse();
    if (params.detail) {
      EvaluationDetail<?> genericResult;
      switch (params.valueType) {
      case "bool":
        EvaluationDetail<Boolean> boolResult =
          client.boolVariationDetail(params.flagKey, params.context, params.defaultValue.booleanValue());
        resp.value = LDValue.of(boolResult.getValue());
        genericResult = boolResult;
        break;
      case "int":
        EvaluationDetail<Integer> intResult =
              client.intVariationDetail(params.flagKey, params.context, params.defaultValue.intValue());
        resp.value = LDValue.of(intResult.getValue());
        genericResult = intResult;
        break;
      case "double":
        EvaluationDetail<Double> doubleResult =
          client.doubleVariationDetail(params.flagKey, params.context, params.defaultValue.doubleValue());
        resp.value = LDValue.of(doubleResult.getValue());
        genericResult = doubleResult;
        break;
      case "string":
        EvaluationDetail<String> stringResult =
            client.stringVariationDetail(params.flagKey, params.context, params.defaultValue.stringValue());
        resp.value = LDValue.of(stringResult.getValue());
        genericResult = stringResult;
        break;
      default:
        EvaluationDetail<LDValue> anyResult =
            client.jsonValueVariationDetail(params.flagKey, params.context, params.defaultValue);
        resp.value = anyResult.getValue();
        genericResult = anyResult;
        break;
      }
      resp.variationIndex = genericResult.getVariationIndex() == EvaluationDetail.NO_VARIATION ?
            null : Integer.valueOf(genericResult.getVariationIndex());
      resp.reason = genericResult.getReason();
    } else {
      switch (params.valueType) {
      case "bool":
        resp.value = LDValue.of(
            client.boolVariation(params.flagKey, params.context, params.defaultValue.booleanValue()));
        break;
      case "int":
        resp.value = LDValue.of(
            client.intVariation(params.flagKey, params.context, params.defaultValue.intValue()));
        break;
      case "double":
        resp.value = LDValue.of(
            client.doubleVariation(params.flagKey, params.context, params.defaultValue.doubleValue()));
        break;
      case "string":
        resp.value = LDValue.of(
            client.stringVariation(params.flagKey, params.context, params.defaultValue.stringValue()));
        break;
      default:
        resp.value =
            client.jsonValueVariation(params.flagKey, params.context, params.defaultValue);
        break;
      }
    }
    return resp;
  }

  private EvaluateAllFlagsResponse doEvaluateAll(EvaluateAllFlagsParams params) {
    List<FlagsStateOption> options = new ArrayList<>();
    if (params.clientSideOnly) {
      options.add(FlagsStateOption.CLIENT_SIDE_ONLY);
    }
    if (params.detailsOnlyForTrackedFlags) {
      options.add(FlagsStateOption.DETAILS_ONLY_FOR_TRACKED_FLAGS);
    }
    if (params.withReasons) {
      options.add(FlagsStateOption.WITH_REASONS);
    }
    FeatureFlagsState state = client.allFlagsState(params.context, options.toArray(new FlagsStateOption[0]));
    EvaluateAllFlagsResponse resp = new EvaluateAllFlagsResponse();
    resp.state = LDValue.parse(JsonSerialization.serialize(state));
    return resp;
  }

  private void doIdentifyEvent(IdentifyEventParams params) {
      client.identify(params.context);
  }

  private void doCustomEvent(CustomEventParams params) {
    if ((params.data == null || params.data.isNull()) && params.omitNullData && params.metricValue == null) {
      client.track(params.eventKey, params.context);
    } else if (params.metricValue == null) {
      client.trackData(params.eventKey, params.context, params.data);
    } else {
      client.trackMetric(params.eventKey, params.context, params.data, params.metricValue.doubleValue());
    }
  }

  private ContextBuildResponse doContextBuild(ContextBuildParams params) {
    LDContext c;
    if (params.multi == null) {
      c = doContextBuildSingle(params.single);
    } else {
      ContextMultiBuilder b = LDContext.multiBuilder();
      for (ContextBuildSingleParams s : params.multi) {
        b.add(doContextBuildSingle(s));
      }
      c = b.build();
    }
    ContextBuildResponse resp = new ContextBuildResponse();
    if (c.isValid()) {
      resp.output = JsonSerialization.serialize(c);
    } else {
      resp.error = c.getError();
    }
    return resp;
  }

  private LDContext doContextBuildSingle(ContextBuildSingleParams params) {
    ContextBuilder b = LDContext.builder(params.key)
        .kind(params.kind)
        .name(params.name);
    if (params.anonymous != null) {
      b.anonymous(params.anonymous.booleanValue());
    }
    if (params.custom != null) {
      for (Map.Entry<String, LDValue> kv : params.custom.entrySet()) {
        b.set(kv.getKey(), kv.getValue());
      }
    }
    if (params.privateAttrs != null) {
      b.privateAttributes(params.privateAttrs);
    }
    return b.build();
  }

  private ContextBuildResponse doContextConvert(ContextConvertParams params) {
    ContextBuildResponse resp = new ContextBuildResponse();
    try {
      LDContext c = JsonSerialization.deserialize(params.input, LDContext.class);
      resp.output = JsonSerialization.serialize(c);
    } catch (Exception e) {
      resp.error = e.getMessage();
    }
    return resp;
  }

  private ContextComparisonResponse doContextComparison(ContextComparisonPairParams params) {
    ContextComparisonResponse resp = new ContextComparisonResponse();
    resp.equals = buildComparisonContext(params.context1).equals(buildComparisonContext(params.context2));
    return resp;
  }

  private LDContext buildComparisonContext(ContextComparisonParams params) {
    if (params.single != null) {
      return buildComparisonSingle(params.single);
    }
    ContextMultiBuilder b = LDContext.multiBuilder();
    for (ContextComparisonSingleParams s : params.multi) {
      b.add(buildComparisonSingle(s));
    }
    return b.build();
  }

  private LDContext buildComparisonSingle(ContextComparisonSingleParams params) {
    ContextBuilder b = LDContext.builder(params.key).kind(params.kind);
    if (params.attributes != null) {
      for (AttributeDefinition a : params.attributes) {
        b.set(a.name, a.value);
      }
    }
    if (params.privateAttributes != null) {
      for (PrivateAttribute p : params.privateAttributes) {
        b.privateAttributes(p.literal ? AttributeRef.fromLiteral(p.value) : AttributeRef.fromPath(p.value));
      }
    }
    return b.build();
  }

  private SecureModeHashResponse doSecureModeHash(SecureModeHashParams params) {
    SecureModeHashResponse resp = new SecureModeHashResponse();
    resp.result = client.secureModeHash(params.context);
    return resp;
  }

  private Representations.MigrationOperationResponse doMigrationOperation(Representations.MigrationOperationParams params) {
    MigrationCallbackService oldService;
    MigrationCallbackService newService;
    try {
      oldService = new MigrationCallbackService(new URL(params.oldEndpoint));
      newService = new MigrationCallbackService(new URL(params.newEndpoint));
    } catch (Exception e) {
      return null;
    }
    MigrationBuilder<String, String, String, String> migrationBuilder = new MigrationBuilder<>(client);
    migrationBuilder.readExecution(getExecution(params.readExecutionOrder));
    migrationBuilder.trackErrors(params.trackErrors);
    migrationBuilder.trackLatency(params.trackLatency);
    migrationBuilder.write(
      (payload) -> getMigrationMethodResult(payload, oldService),
      payload -> getMigrationMethodResult(payload, newService));
    if (params.trackConsistency) {
      migrationBuilder.read(
        (payload -> getMigrationMethodResult(payload, oldService)),
        (payload) -> getMigrationMethodResult(payload, newService),
        (a, b) -> a.equals(b));
    } else {
      migrationBuilder.read((payload -> getMigrationMethodResult(payload, oldService)),
        (payload) -> getMigrationMethodResult(payload, newService));
    }
    Optional<Migration<String, String, String, String>> opt = migrationBuilder.build();
    if (!opt.isPresent()) {
      return null;
    }
    Migration<String, String, String, String> migration = opt.get();

    switch (params.operation) {
      case "read": {
        Migration.MigrationResult<String> res = migration.read(
          params.key,
          params.context,
          MigrationStage.of(params.defaultStage, MigrationStage.OFF),
          params.payload);
        Representations.MigrationOperationResponse response = new Representations.MigrationOperationResponse();
        if (res.isSuccess()) {
          response.result = res.getResult().orElse(null);
        } else {
          response.error = res.getException().map(ex -> ex.getMessage()).orElse(null);
        }
        return response;
      }
      case "write": {
        Migration.MigrationWriteResult<String> res = migration.write(
          params.key,
          params.context,
          MigrationStage.of(params.defaultStage, MigrationStage.OFF),
          params.payload);
        Representations.MigrationOperationResponse response = new Representations.MigrationOperationResponse();
        if (res.getAuthoritative().isSuccess()) {
          response.result = res.getAuthoritative().getResult().orElse(null);
        } else {
          response.error = res.getAuthoritative()
            .getException().map(ex -> ex.getMessage()).orElse(null);
        }
        return response;
      }
      default:
        return null;
    }
  }

  @NotNull
  private static MigrationMethodResult<String> getMigrationMethodResult(String payload, MigrationCallbackService oldService) {
      String response = oldService.post(payload);
      return MigrationMethodResult.Success(response);
  }

  private MigrationExecution getExecution(String execution) {
    switch (execution) {
      case "serial":
        return MigrationExecution.Serial(MigrationSerialOrder.FIXED);
      case "random":
        return MigrationExecution.Serial(MigrationSerialOrder.RANDOM);
      case "concurrent":
        return MigrationExecution.Parallel();
      default:
        throw new RuntimeException("Invalid execution mode");
    }
  }

  public void close() {
    listeners.closeAll();
    try {
      client.close();
    } catch (Exception e) {
      logger.error("Unexpected error from LDClient.close(): {}", e);
    }
    logger.info("Test ended");
  }

  private LDConfig buildSdkConfig(SdkConfigParams params, String tag) {
    LDConfig.Builder builder = new LDConfig.Builder();

    builder.logging(Components.logging().baseLoggerName(tag + ".sdk"));

    if (params.startWaitTimeMs != null) {
      builder.startWait(Duration.ofMillis(params.startWaitTimeMs.longValue()));
    }

    ServiceEndpointsBuilder endpoints = Components.serviceEndpoints();

    if (params.streaming != null) {
      endpoints.streaming(params.streaming.baseUri);
      StreamingDataSourceBuilder dataSource = Components.streamingDataSource();
      if (params.streaming.initialRetryDelayMs > 0) {
        dataSource.initialReconnectDelay(Duration.ofMillis(params.streaming.initialRetryDelayMs));
      }
      dataSource.payloadFilter(params.streaming.filter);
      builder.dataSource(dataSource);
    } else if (params.polling != null && params.dataSystem == null) {
      // v2 harness: top-level polling only (no dataSystem); use FDv1 polling data source
      PollingDataSourceBuilder pollingDataSource = Components.pollingDataSource();
      if (params.polling.pollIntervalMs != null) {
        pollingDataSource.pollInterval(Duration.ofMillis(params.polling.pollIntervalMs));
      }
      if (params.polling.filter != null && !params.polling.filter.isEmpty()) {
        pollingDataSource.payloadFilter(params.polling.filter);
      }
      builder.dataSource(pollingDataSource);
    }

    if (params.events == null) {
      builder.events(Components.noEvents());
    } else {
      endpoints.events(params.events.baseUri);
      EventProcessorBuilder eb = Components.sendEvents()
          .allAttributesPrivate(params.events.allAttributesPrivate)
          .enableGzipCompression(params.events.enableGzip);
      if (params.events.capacity > 0) {
        eb.capacity(params.events.capacity);
      }
      if (params.events.flushIntervalMs != null) {
        eb.flushInterval(Duration.ofMillis(params.events.flushIntervalMs.longValue()));
      }
      if (params.events.globalPrivateAttributes != null) {
        eb.privateAttributes(params.events.globalPrivateAttributes);
      }
      builder.events(eb);
      builder.diagnosticOptOut(!params.events.enableDiagnostics);
    }

    if (params.bigSegments != null) {
      BigSegmentsConfigurationBuilder bsb = Components.bigSegments(
          new BigSegmentStoreFixture(new BigSegmentCallbackService(params.bigSegments.callbackUri)));
      if (params.bigSegments.staleAfterMs != null) {
        bsb.staleAfter(Duration.ofMillis(params.bigSegments.staleAfterMs));
      }
      if (params.bigSegments.statusPollIntervalMs != null) {
        bsb.statusPollInterval(Duration.ofMillis(params.bigSegments.statusPollIntervalMs));
      }
      if (params.bigSegments.userCacheSize != null) {
        bsb.userCacheSize(params.bigSegments.userCacheSize);
      }
      if (params.bigSegments.userCacheTimeMs != null) {
        bsb.userCacheTime(Duration.ofMillis(params.bigSegments.userCacheTimeMs));
      }
      builder.bigSegments(bsb);
    }

    if (params.tags != null) {
      ApplicationInfoBuilder ab = Components.applicationInfo();
      if (params.tags.applicationId != null) {
        ab.applicationId(params.tags.applicationId);
      }
      if (params.tags.applicationVersion != null) {
        ab.applicationVersion(params.tags.applicationVersion);
      }
      builder.applicationInfo(ab);
    }

    if (params.serviceEndpoints != null) {
      if (params.serviceEndpoints.streaming != null) {
        endpoints.streaming(params.serviceEndpoints.streaming);
      }
      if (params.serviceEndpoints.polling != null) {
        endpoints.polling(params.serviceEndpoints.polling);
      }
      if (params.serviceEndpoints.events != null) {
        endpoints.events(params.serviceEndpoints.events);
      }
    }

    if (params.polling != null && params.polling.baseUri != null && !params.polling.baseUri.toString().trim().isEmpty()) {
      endpoints.polling(params.polling.baseUri);
    }

    builder.serviceEndpoints(endpoints);

    if (params.wrapper != null) {
      // The harness sends "" for an unset name or version. The SDK treats only null as unset.
      builder.wrapper(Components.wrapperInfo()
          .wrapperName(emptyToNull(params.wrapper.name))
          .wrapperVersion(emptyToNull(params.wrapper.version)));
    }

    if (params.proxy != null && params.proxy.httpProxy != null) {
      URI proxyUri = URI.create(params.proxy.httpProxy);
      HttpConfigurationBuilder http = Components.httpConfiguration()
          .proxyHostAndPort(proxyUri.getHost(), proxyUri.getPort());
      builder.http(http);
    }

    if (params.hooks != null && params.hooks.hooks != null) {
      List<Hook> hookList = new ArrayList<>();
      for (HookConfig hookConfig : params.hooks.hooks) {

        HookCallbackService callbackService = new HookCallbackService(hookConfig.callbackUri);
        TestHook testHook = new TestHook(
            hookConfig.name,
            callbackService,
            hookConfig.data != null ? hookConfig.data.beforeEvaluation : Collections.emptyMap(),
            hookConfig.data != null ? hookConfig.data.afterEvaluation : Collections.emptyMap(),
            hookConfig.errors != null ? hookConfig.errors.beforeEvaluation : null,
            hookConfig.errors != null ? hookConfig.errors.afterEvaluation : null
        );
        hookList.add(testHook);
      }
      builder.hooks(Components.hooks().setHooks(hookList));
    }

    if (params.persistentDataStore != null) {
      builder.dataStore(buildPersistentStore(params.persistentDataStore));
      // With a store and no data source, the SDK reads only from the store.
      if (params.streaming == null && params.polling == null && params.serviceEndpoints == null
          && params.dataSystem == null) {
        builder.dataSource(Components.externalUpdatesOnly());
      }
    }

    if (params.dataSystem != null) {
      DataSystemBuilder dataSystemBuilder = Components.dataSystem().custom();

      if (params.dataSystem.store != null && params.dataSystem.store.persistentDataStore != null) {
        DataSystemConfiguration.DataStoreMode storeMode =
            params.dataSystem.storeMode != null && params.dataSystem.storeMode == StoreMode.READ_WRITE
                ? DataSystemConfiguration.DataStoreMode.READ_WRITE
                : DataSystemConfiguration.DataStoreMode.READ_ONLY;
        dataSystemBuilder.persistentStore(buildPersistentStore(params.dataSystem.store.persistentDataStore), storeMode);
      }

      // Configure initializers
      if (params.dataSystem.initializers != null && params.dataSystem.initializers.length > 0) {
        List<DataSourceBuilder<Initializer>> initializers = new ArrayList<>();
        for (SdkConfigDataInitializerParams initializer : params.dataSystem.initializers) {
          if (initializer.polling != null) {
            FDv2PollingInitializerBuilder pollingBuilder = DataSystemComponents.pollingInitializer();
            if (initializer.polling.baseUri != null) {
              ServiceEndpointsBuilder endpointOverride = Components.serviceEndpoints().polling(initializer.polling.baseUri);
              pollingBuilder.serviceEndpointsOverride(endpointOverride);
            }
            // Note: pollInterval is not available for initializers, only for synchronizers
            if (params.dataSystem.payloadFilter != null && !params.dataSystem.payloadFilter.isEmpty()) {
              pollingBuilder.payloadFilter(params.dataSystem.payloadFilter);
            }
            initializers.add(pollingBuilder);
          }
        }
        if (!initializers.isEmpty()) {
          dataSystemBuilder.initializers(initializers.toArray(new DataSourceBuilder[0]));
        }
      }


      if (params.dataSystem.synchronizers != null && params.dataSystem.synchronizers.length > 0) {
        List<DataSourceBuilder<Synchronizer>> synchronizerBuilders = new ArrayList<>();
        for (SdkConfigSynchronizerParams syncParams : params.dataSystem.synchronizers) {
          DataSourceBuilder<Synchronizer> sync = createSynchronizer(syncParams, params.dataSystem.payloadFilter);
          if (sync != null) {
            synchronizerBuilders.add(sync);
          }
        }
        if (!synchronizerBuilders.isEmpty()) {
          dataSystemBuilder.synchronizers(synchronizerBuilders.toArray(new DataSourceBuilder[0]));
        }
      }

      // Configure the FDv1 fallback synchronizer. This is engaged only when the server returns
      // the X-LD-FD-Fallback directive; it lives outside the FDv2 Primary/Fallback synchronizer
      // chain configured above. The test harness sends this as a dedicated top-level field --
      // do not infer it from the FDv2 synchronizer list.
      if (params.dataSystem.fdv1Fallback != null) {
        SdkConfigPollingParams fdv1Params = params.dataSystem.fdv1Fallback;
        if (fdv1Params.baseUri != null) {
          endpoints.polling(fdv1Params.baseUri);
        }
        PollingDataSourceBuilder fdv1Polling = Components.pollingDataSource();
        if (fdv1Params.pollIntervalMs != null) {
          fdv1Polling.pollInterval(Duration.ofMillis(fdv1Params.pollIntervalMs));
        }
        if (params.dataSystem.payloadFilter != null && !params.dataSystem.payloadFilter.isEmpty()) {
          fdv1Polling.payloadFilter(params.dataSystem.payloadFilter);
        }
        dataSystemBuilder.fDv1FallbackSynchronizer(fdv1Polling);
      }

      if (params.overrides != null) {
        dataSystemBuilder.overrides(makeOverridesConfig(params.overrides));
      }

      builder.dataSystem(dataSystemBuilder);
    } else if (params.overrides != null) {
      throw new IllegalArgumentException("flag overrides require the data system to be configured");
    }

    return builder.build();
  }

  private static PersistentDataStoreBuilder buildPersistentStore(SdkConfigPersistentDataStoreParams params) {
    SdkConfigPersistentStoreParams store = params.store;
    PersistentDataStoreBuilder builder;
    switch (store.type) {
      case PersistentStoreType.REDIS: {
        RedisStoreBuilder<PersistentDataStore> redis = Redis.dataStore().uri(URI.create(store.dsn));
        if (store.prefix != null) {
          redis.prefix(store.prefix);
        }
        builder = Components.persistentDataStore(redis);
        break;
      }
      case PersistentStoreType.DYNAMODB: {
        // The harness creates this table in its local DynamoDB.
        DynamoDbStoreBuilder<PersistentDataStore> dynamo = DynamoDb.dataStore("sdk-contract-tests")
            .endpoint(URI.create(store.dsn))
            .region(Region.US_EAST_1)
            .credentials(StaticCredentialsProvider.create(AwsBasicCredentials.create("dummy", "dummy")));
        if (store.prefix != null) {
          dynamo.prefix(store.prefix);
        }
        builder = Components.persistentDataStore(dynamo);
        break;
      }
      case PersistentStoreType.CONSUL: {
        // The harness sends the Consul agent address as host:port, without a scheme.
        ConsulDataStoreBuilder consul;
        try {
          consul = Consul.dataStore().url(new URL("http://" + store.dsn));
        } catch (MalformedURLException e) {
          throw new IllegalArgumentException("invalid Consul address: " + store.dsn, e);
        }
        if (store.prefix != null) {
          consul.prefix(store.prefix);
        }
        builder = Components.persistentDataStore(consul);
        break;
      }
      default:
        throw new IllegalArgumentException("unsupported persistent store type: " + store.type);
    }

    if (params.cache != null && params.cache.mode != null) {
      switch (params.cache.mode) {
        case PersistentCacheMode.OFF:
          builder.noCaching();
          break;
        case PersistentCacheMode.TTL:
          builder.cacheSeconds(params.cache.ttl);
          break;
        case PersistentCacheMode.INFINITE:
          builder.cacheForever();
          break;
        default:
          throw new IllegalArgumentException("unsupported persistent cache mode: " + params.cache.mode);
      }
    }
    return builder;
  }

  private static FileOverrideSourceBuilder makeOverridesConfig(SdkConfigOverridesParams params) {
    FileOverrideSourceBuilder overrides = FileOverrides.source();
    if (params.filePaths != null) {
      overrides.filePaths(params.filePaths);
    }
    if (params.duplicateKeysHandling != null) {
      switch (params.duplicateKeysHandling) {
      case "fail":
        overrides.duplicateKeysHandling(FileData.DuplicateKeysHandling.FAIL);
        break;
      case "ignore":
        overrides.duplicateKeysHandling(FileData.DuplicateKeysHandling.IGNORE);
        break;
      default:
        throw new IllegalArgumentException("unknown duplicate keys handling: " + params.duplicateKeysHandling);
      }
    }
    if (params.changeDetection != null) {
      switch (params.changeDetection) {
      case "polling":
        overrides.changeDetection(FileOverrides.ChangeDetection.POLLING);
        break;
      case "watching":
        overrides.changeDetection(FileOverrides.ChangeDetection.WATCHING);
        break;
      default:
        throw new IllegalArgumentException("unknown change detection mode: " + params.changeDetection);
      }
    }
    if (params.pollIntervalMs != null) {
      overrides.pollInterval(Duration.ofMillis(params.pollIntervalMs));
    }
    return overrides;
  }

  private DataSourceBuilder<Synchronizer> createSynchronizer(
      SdkConfigSynchronizerParams synchronizer,
      String payloadFilter) {
    if (synchronizer.polling != null) {
      FDv2PollingSynchronizerBuilder pollingBuilder = DataSystemComponents.pollingSynchronizer();
      if (synchronizer.polling.baseUri != null) {
        ServiceEndpointsBuilder endpointOverride = Components.serviceEndpoints().polling(synchronizer.polling.baseUri);
        pollingBuilder.serviceEndpointsOverride(endpointOverride);
      }
      if (synchronizer.polling.pollIntervalMs != null) {
        pollingBuilder.pollInterval(Duration.ofMillis(synchronizer.polling.pollIntervalMs));
      }
      if (payloadFilter != null && !payloadFilter.isEmpty()) {
        pollingBuilder.payloadFilter(payloadFilter);
      }
      return pollingBuilder;
    } else if (synchronizer.streaming != null) {
      FDv2StreamingSynchronizerBuilder streamingBuilder = DataSystemComponents.streamingSynchronizer();
      if (synchronizer.streaming.baseUri != null) {
        ServiceEndpointsBuilder endpointOverride = Components.serviceEndpoints().streaming(synchronizer.streaming.baseUri);
        streamingBuilder.serviceEndpointsOverride(endpointOverride);
      }
      if (synchronizer.streaming.initialRetryDelayMs != null) {
        streamingBuilder.initialReconnectDelay(Duration.ofMillis(synchronizer.streaming.initialRetryDelayMs));
      }
      if (payloadFilter != null && !payloadFilter.isEmpty()) {
        streamingBuilder.payloadFilter(payloadFilter);
      }
      return streamingBuilder;
    }
    return null;
  }

  private static String emptyToNull(String s) {
    return s == null || s.isEmpty() ? null : s;
  }
}
