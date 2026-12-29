package com.tjclp.fastmcp

export core.{
  toAst,
  toJsonString,
  AsResourceBody,
  AudioContent,
  Content,
  EmbeddedResource,
  EventBatch,
  EventDeliveryMode,
  EventFeed,
  EventOccurrence,
  EventPayloadEncoder,
  EventPoll,
  EventSubscription,
  EventUpdate,
  ImageContent,
  LoggingLevel,
  McpApps,
  McpCodec,
  McpDecodeContext,
  McpDecoder,
  McpEncoder,
  McpEvent,
  McpEvents,
  McpInputCodec,
  McpPrompt,
  McpSchema,
  McpStaticResource,
  McpTemplateResource,
  McpTool,
  McpUiResource,
  McpUiResourceCsp,
  McpUiResourceMeta,
  McpUiResourcePermissions,
  McpUiToolMeta,
  McpUiVisibility,
  Message,
  Param,
  ProgressToken,
  Prompt,
  PromptArgument,
  PromptDefinition,
  Resource,
  ResourceArgument,
  ResourceDefinition,
  ResourceLink,
  Role,
  TaskOwnerKey,
  TaskSupport,
  TextContent,
  ToHandlerEffect,
  Tool,
  ToolAnnotations,
  ToolDefinition,
  ToolExample,
  ToolInputSchema,
  ToolSchemaProvider
}
// `resources/read` payloads and `EmbeddedResource.resource`: the text-or-blob ADT.
export core.wire.{BlobResourceContents, ResourceContents, TextResourceContents}
// Shapes a handler must NAME to call the public `McpContext` / `McpServer` surface: the
// server→client request params and results (`createMessage`, `elicit` / `elicitUrl`, `listRoots`),
// the client identity snapshots (`getClientInfo` / `getClientCapabilities`) and the
// `completion/complete` provider's input and output. `core.wire.Tool` (the sampling `tools`
// element) stays unexported: it would collide with the `@Tool` annotation exported above.
export core.wire.{
  ClientCapabilities,
  CompleteRequestParams,
  Completion,
  CompletionArgument,
  CompletionContext,
  CompletionReference,
  CreateMessageRequestParams,
  CreateMessageResult,
  ElicitRequestParams,
  ElicitRequestUrlParams,
  ElicitResult,
  Implementation,
  ListRootsResult,
  ModelHint,
  ModelPreferences,
  PromptReference,
  ResourceTemplateReference,
  Root,
  SamplingMessage,
  ToolChoice
}
// Skills extension (io.modelcontextprotocol/skills): the authoring types, the URI policy, the
// verification helpers and the wire entry shapes a server author or a host-side verifier names.
export core.skills.{
  HeldEntry,
  McpSkill,
  SkillError,
  SkillFile,
  SkillIdentity,
  SkillSnapshot,
  SkillUri,
  SkillVerifier,
  VerificationFailure,
  VerificationOutcome
}
export core.wire.{Skill, SkillFrontmatter, SkillResource, SkillResources, Skills}
export server.skills.{SkillFileContent, SkillProvider}
// Every given of `McpEncoder` except the implicit-scope-only fallbacks (see
// `McpEncoderImplicitScopeOnly`): those stay behind a user's own instances.
export core.McpEncoder.{derivedZioJsonEnumEncoder as _, given}
export core.ToHandlerEffect.given
// Native-core shared codec + schema derivation (one copy for both platforms).
export core.ToolSchemaProviders.given
export codec.McpDecoders.given
export macros.RegistrationMacro.*
export server.{
  ChangeNotificationSettings,
  CompletionHandler,
  ConnectionSettings,
  EventSettings,
  Http,
  HttpRoute,
  HttpRouteRequest,
  HttpRouteResponse,
  LimitSettings,
  McpContext,
  McpExtension,
  McpServer,
  McpServerApp,
  McpServerCore,
  McpServerCoreFactory,
  McpServerSettings,
  SkillSettings,
  Stdio,
  StoredWebhook,
  TaskSettings,
  Transport,
  TransportRunner,
  WebhookSettings,
  WebhookStore
}
export server.McpServer.given
