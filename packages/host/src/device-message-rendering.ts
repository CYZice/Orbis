import {
  DISPLAY_PROJECTION_VERSION, LEGACY_DISPLAY_PROJECTION_VERSION, RemoteContentSchema, downgradeMessageForLegacy,
  normalizeCodexMessage, normalizeWritingMessage, projectDisplayEntries, renderStreamingMarkdown, hasCitationSuffix, hasCodexDirective,
  type ChatMessage, type RemoteContent, type RemoteSessionEntry, type RuntimeEvent,
} from "@orbis/protocol";
import { tmpdir } from "node:os";
import { codexUserAttachmentEnvelope } from "./codex-user-attachment-envelope.js";
import { MessageFileReferences, validMessageFilePathText } from "./message-file-references.js";
import { projectWorkspaceOutputs } from "./workspace-output-references.js";

const maxStreams = 64;
const maxStreamLength = 256 * 1024;
type JsonObject = Record<string, unknown>;
type Stream = { raw: string; visible: string; pending: boolean; excessive?: true };
type Projection = { rich: boolean; codex: boolean; cwd?: string; generatedImagePath?: (messageId: string) => string | undefined };

/** The source retains canonical entries. This adapter only projects the device wire view. */
export class DeviceMessageRendering {
  readonly #files: MessageFileReferences;
  readonly #previews = new WeakMap<RuntimeEvent, RuntimeEvent>();
  readonly #streams = new Map<string, Stream>();
  readonly #history = new WeakMap<object, Map<string, RuntimeEvent>>();

  constructor(files: MessageFileReferences) { this.#files = files; }

  /** Observe the source once, even when no phone is subscribed to the conversation. */
  observe(runtimeId: string, event: RuntimeEvent): void {
    switch (event.type) {
      case "message.started": {
        if (event.message.role !== "assistant") break;
        const text = event.message.content[0];
        const raw = text?.type === "text" ? text.text : "";
        const visible = renderStreamingMarkdown(raw);
        this.#setStream(`${runtimeId}\0${event.message.messageId}`, { raw, visible: visible.text, pending: visible.pending });
        if (text?.type === "text" && text.text !== visible.text) this.#previews.set(event, { ...event, message: {
          ...event.message, content: [{ ...text, text: visible.text }, ...event.message.content.slice(1)],
        } });
        break;
      }
      case "message.delta":
        this.#previews.set(event, this.#delta(runtimeId, event));
        break;
      case "message.finished":
        this.#streams.delete(`${runtimeId}\0${event.message.messageId}`);
        break;
      case "turn.finished":
        this.releaseRuntime(runtimeId);
        break;
    }
  }

  project(deviceId: string, message: object, options: Projection): object {
    const envelope = object(message);
    if (envelope?.type !== "runtime.event" || !object(envelope.event)) return message;
    const event = envelope.event as RuntimeEvent;
    const runtimeId = String(envelope.runtimeId);
    const resolve = (path: string) => options.rich ? this.#files.register(path, options.cwd, deviceId, runtimeId) : undefined;
    const projectMediaBlock = (block: RemoteContent, role: ChatMessage["role"]): RemoteContent => {
      if (block.type === "tool_call" && block.sourcePath !== undefined) {
        const name = block.sourcePath.split(/[\\/]/u).at(-1) || "image";
        const file = resolve(block.sourcePath);
        return file === undefined ? { ...block, sourcePath: undefined }
          : { ...block, sourcePath: undefined, file: { fileName: name, referenceId: file.referenceId } };
      }
      if (block.type !== "render" || !["image", "attachment"].includes(block.renderKind) || block.sourcePath === undefined) return block;
      const name = block.text.split(/[\\/]/u).at(-1) || "image";
      const file = resolve(block.sourcePath);
      return file === undefined ? { type: "render", renderKind: block.renderKind, text: block.renderKind === "image" ? "图片不可用" : name }
        : { type: "render", renderKind: "file_reference", ...(role === "user" ? {} : { purpose: "output" as const }), text: name,
          file: { fileName: name, referenceId: file.referenceId } };
    };
    const project = (value: ChatMessage, streaming = false): ChatMessage => {
      const registered = new Map<string, string>();
      const register = (path: string) => {
        const file = resolve(path);
        if (file) registered.set(file.referenceId, file.key);
        return file;
      };
      const source = normalizeWritingMessage(value);
      const projected = options.codex ? normalizeCodexMessage(source, register, streaming) : source;
      let normalized = { ...projected, content: projected.content.map(block => projectMediaBlock(block, projected.role)) };
      if (options.codex && value.role === "user") {
        const images = new Set(normalized.content.flatMap(block => block.type === "render" && block.renderKind === "file_reference" && block.file
          ? [block.file.fileName.toLowerCase()] : []));
        normalized = { ...normalized, content: normalized.content.flatMap((block): ChatMessage["content"] => {
          if (block.type !== "text") return [block];
          const envelope = codexUserAttachmentEnvelope(block.text);
          if (!envelope) return [block];
          return [
            ...(envelope.text ? [{ ...block, text: envelope.text }] : []),
            ...envelope.clipboardNames.flatMap((name): ChatMessage["content"] => {
              if (images.has(name.toLowerCase())) return [];
              images.add(name.toLowerCase());
              // Resolve relative to the actual Host temp directory; the existing resolver
              // confines real paths to this root, including when a symlink exists.
              const file = options.rich ? this.#files.register(name, tmpdir(), deviceId, runtimeId) : undefined;
              return file ? [{ type: "render", renderKind: "file_reference", text: name, file: { fileName: name, referenceId: file.referenceId } }]
                : [{ type: "render", renderKind: "image", text: name }];
            }),
          ];
        }) };
      }
      if (!options.rich) return downgradeMessageForLegacy(normalized);
      if (streaming || value.role !== "assistant") return normalized;
      const known = new Set(normalized.content.flatMap(block => {
        const key = block.type === "render" && block.purpose === "output" && registered.get(block.file?.referenceId ?? "");
        return key ? [key] : [];
      }));
      if (options.generatedImagePath && normalized.content.some(block => block.type === "render" && block.renderKind === "codex_generated_image")) {
        const path = options.generatedImagePath(normalized.messageId);
        const name = path?.split(/[\\/]/u).at(-1);
        if (path && name && name.length <= 255 && validMessageFilePathText(path)) {
          const file = resolve(path);
          if (file) normalized = { ...normalized, content: normalized.content.flatMap((block): ChatMessage["content"] => {
            if (block.type !== "render" || block.renderKind !== "codex_generated_image") return [block];
            if (known.has(file.key)) return [];
            known.add(file.key);
            return [{ type: "render", renderKind: "file_reference", purpose: "output", text: name,
              file: { fileName: name, referenceId: file.referenceId } }];
          }) };
        }
      }
      return options.cwd ? projectWorkspaceOutputs(normalized, options.cwd, resolve, known) : normalized;
    };
    let next: RuntimeEvent = event;
    switch (event.type) {
      case "message.started":
      case "message.finished": {
        const preview = event.type === "message.started" ? this.#previews.get(event) : undefined;
        if (preview?.type === "message.started") {
          next = { ...preview, message: project(preview.message, true) };
          break;
        }
        const rendered = project(event.message, event.type === "message.started");
        if (rendered !== event.message) next = { ...event, message: rendered };
        break;
      }
      case "message.delta":
        next = this.#previews.get(event) ?? event;
        break;
      case "session.snapshot":
      case "session.patch": {
        const cacheKey = JSON.stringify([deviceId, options.rich, options.codex, options.cwd ?? null]);
        const cached = this.#history.get(event)?.get(cacheKey);
        if (cached) { next = cached; break; }
        const display = event.display;
        if (display && ![DISPLAY_PROJECTION_VERSION, LEGACY_DISPLAY_PROJECTION_VERSION].includes(display.projectionVersion)) break;
        // Rebuild released adapter projections from the same canonical batch where available.
        // The producer still owns ordering, visibility, and compaction anchors.
        const entries = new Map(event.entries?.map(entry => [entry.entryId, entry]));
        const wireEntries = event.entries?.map(entry => {
          const native = object(entry.data.message);
          if (!native || !Array.isArray(native.content) || !native.content.some(hasMediaPath)) return entry;
          // Wire entries can be persisted independently of display. Rewrite only the media blocks.
          const role = native.role === "user" ? "user" : "assistant";
          const content = native.content.map(raw => {
            if (!hasMediaPath(raw)) return raw;
            const parsed = RemoteContentSchema.safeParse(raw);
            if (parsed.success) return projectMediaBlock(parsed.data, role);
            const block = { ...raw };
            delete block.sourcePath;
            return block;
          });
          return { ...entry, data: { ...entry.data, message: { ...native, content } } };
        });
        const batch = display && {
          ...display, projectionVersion: options.rich ? DISPLAY_PROJECTION_VERSION : LEGACY_DISPLAY_PROJECTION_VERSION,
          entries: display.entries.map(row => {
            if (!row.message) return row;
            const native = row.entryId === null ? undefined : entries.get(row.entryId);
            const message = native && display.projectionVersion === LEGACY_DISPLAY_PROJECTION_VERSION && hasSpecialBlock(native)
              ? projectEntry(native) ?? row.message : row.message;
            const rendered = project(message);
            return rendered === row.message ? row : { ...row, message: rendered };
          }),
        };
        const live = event.live && { ...event.live, messages: event.live.messages.map(item => ({ ...item, message: project(item.message, !item.finished) })) };
        next = { ...event, ...(wireEntries ? { entries: wireEntries } : {}), ...(batch ? { display: batch } : {}),
          ...(live ? { live } : {}) } as typeof event;
        const variants = this.#history.get(event) ?? new Map<string, RuntimeEvent>();
        variants.set(cacheKey, next); this.#history.set(event, variants);
        break;
      }
      case "session.entry.result": {
        const entry = event.entry;
        if (entry && (hasSpecialBlock(entry) || (options.cwd && options.rich) || (options.codex && entryContainsDirective(entry)))) {
          const original = projectEntry(entry);
          if (original) {
            const rendered = project(original);
            if (rendered !== original || hasSpecialBlock(entry)) next = { ...event, entry: { ...entry, data: { ...entry.data,
              message: { ...object(entry.data.message), ...rendered },
            } } };
          }
        }
        break;
      }
    }
    return next === event ? message : { ...envelope, event: next };
  }

  #delta(runtimeId: string, event: Extract<RuntimeEvent, { type: "message.delta" }>): RuntimeEvent {
    if ((event.contentType ?? "text") !== "text") return event;
    const key = `${runtimeId}\0${event.messageId}`;
    const previous = this.#streams.get(key) ?? { raw: "", visible: "", pending: false };
    if (previous.excessive) return { ...event, delta: "" };
    const raw = previous.raw + event.delta;
    if (raw.length > maxStreamLength) {
      this.#setStream(key, { raw: "", visible: "", pending: false, excessive: true });
      return { ...event, delta: "" }; // Authoritative finish/patch restores large bodies.
    }
    if (!previous.pending && !hasCodexDirective(event.delta) && !hasCitationSuffix(raw)) {
      this.#setStream(key, { raw, visible: previous.visible + event.delta, pending: false });
      return event;
    }
    const { text, pending } = renderStreamingMarkdown(raw);
    // A later delimiter can reclassify an unfinished Markdown span. Finish/patch will replace an
    // already emitted prefix; never append bytes based on a different prefix.
    if (!text.startsWith(previous.visible)) {
      this.#setStream(key, { raw, visible: previous.visible, pending: true });
      return { ...event, delta: "" };
    }
    this.#setStream(key, { raw, visible: text, pending });
    return { ...event, delta: text.slice(previous.visible.length) };
  }

  releaseRuntime(runtimeId: string): void {
    const prefix = `${runtimeId}\0`;
    for (const key of this.#streams.keys()) if (key.startsWith(prefix)) this.#streams.delete(key);
  }

  #setStream(key: string, value: Stream): void {
    this.#streams.delete(key); this.#streams.set(key, value);
    while (this.#streams.size > maxStreams) this.#streams.delete(this.#streams.keys().next().value!);
  }
}

function projectEntry(entry: RemoteSessionEntry): ChatMessage | undefined {
  return projectDisplayEntries([entry], entry.entryId, { boundaryParentId: entry.parentId }).entries[0]?.message ?? undefined;
}
function hasSpecialBlock(entry: RemoteSessionEntry): boolean {
  const content = object(entry.data.message)?.content ?? (entry.type === "custom_message" ? entry.data.content : undefined);
  return Array.isArray(content) && content.some(block => hasMediaPath(block) ||
    ["image", "input_image", "localImage", "document", "attachment", "localDocument", "citation", "render"].includes(String(object(block)?.type)));
}
function hasMediaPath(raw: unknown): raw is JsonObject {
  const block = object(raw);
  return (block?.type === "tool_call" || block?.type === "render" && ["image", "attachment"].includes(String(block.renderKind)))
    && typeof block.sourcePath === "string";
}
function entryContainsDirective(entry: RemoteSessionEntry): boolean {
  const content = object(entry.data.message)?.content;
  return typeof content === "string" ? hasCodexDirective(content) : Array.isArray(content) && content.some(raw => {
    const block = object(raw);
    return block?.type === "text" && typeof block.text === "string" && hasCodexDirective(block.text);
  });
}
function object(value: unknown): JsonObject | undefined {
  return value !== null && typeof value === "object" && !Array.isArray(value) ? value as JsonObject : undefined;
}
