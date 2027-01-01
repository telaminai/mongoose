# Mongoose Server

# [Main Documentation](https://telaminai.github.io/mongoose/)

Mongoose Server is a high‑performance, event‑driven server framework for building scalable, composable event processing
applications. It wires event sources, processors, sinks, and services, and manages their lifecycle and threading so you
can focus on business logic.

## Why Mongoose Server?

- Performance: Agent‑based concurrency with configurable idle strategies enables very high throughput and predictable
  latency.
- Ease of development: Compose processors and services, configure via YAML or Java, and get built‑in lifecycle and
  service injection.
- Plugin architecture: Clean extension points for event feeds, sinks, services, and dispatch strategies so you can
  tailor the runtime.
- Operational control: Admin commands, scheduling, logging/audit support, and dynamic registration make operations
  simpler.

## Run a Fluxtion application on Mongoose

Mongoose hosts [Fluxtion](https://github.com/telaminai/fluxtion) processors: the processor holds the logic, Mongoose
supplies the feeds, sinks, threads and admin. To start a Fluxtion application on Mongoose, download the
[Java-authoring starter](https://fluxtion-playground.dev/start/scaffold?template=java-authoring), a Maven project with
the graph written in plain Java. Its first build generates the processor on the hosted Fluxtion compiler under your
compiler sign-in ([how to sign in](https://telaminai.github.io/fluxtion/home/quickstart-aot/#1-sign-in-to-the-compiler)).
Mongoose itself needs only `fluxtion-runtime` and no sign-in.

## Minimal bootstrap from code (using EventProcessorConfig):

```java
import com.telamin.mongoose.config.MongooseServerConfig;
import com.telamin.mongoose.config.EventProcessorConfig;
import com.telamin.mongoose.config.EventFeedConfig;
import com.telamin.mongoose.config.EventSinkConfig;
import com.fluxtion.agrona.concurrent.BusySpinIdleStrategy;

var handlerCfg = EventProcessorConfig.builder()
        .customHandler(new BuilderApiExampleHandler())
        .build();

EventFeedConfig<?> fileFeedCfg = EventFeedConfig.builder()
        .instance(fileSource)
        .name("fileFeed")
        .broadcast(true)
        .agent("file-source-agent", new BusySpinIdleStrategy())
        .build();

EventFeedConfig<?> memFeedCfg = EventFeedConfig.builder()
        .instance(inMemSource)
        .name("inMemFeed")
        .broadcast(true)
        .agent("memory-source-agent", new BusySpinIdleStrategy())
        .build();

EventSinkConfig<FileMessageSink> sinkCfg = EventSinkConfig.<FileMessageSink>builder()
        .instance(fileSink)
        .name("fileSink")
        .build();

MongooseServerConfig app = MongooseServerConfig.builder()
        .addProcessor("processor-agent", "example-processor", handlerCfg)
        .addEventFeed(fileFeedCfg)
        .addEventFeed(memFeedCfg)
        .addEventSink(sinkCfg)
        .build();

var server = com.telamin.mongoose.MongooseServer.bootServer(app, logRecordListener);
```

## No analytics calls

Mongoose makes no analytics or usage-reporting calls. Chronicle Queue, which backs audit capture, reports
usage to Google Analytics by default; Mongoose leaves its analytics jar off the classpath and sets
`chronicle.analytics.disable=true` before any queue opens, unless you set that property yourself.

## Documentation

- [Main documentation site](https://telaminai.github.io/mongoose/)
- [Control-plane contracts](docs/reference/control-plane-contracts.md): what adding and stopping processors,
  services, shutdown, audit capture and replay guarantee, and how each fails
- [Glossary](docs/reference/glossary.md)
- [Release notes for Mongoose 1.4.1](docs/release/release-notes-1.4.1.md)
- [Release notes for unreleased changes](docs/release/release-notes-unreleased.md)

## License

Mongoose is dual-licensed: under the GNU Affero General Public License v3.0 (AGPL-3.0-only, see
[LICENSE](./LICENSE)), or under a commercial licence from Telamin, which lets you use it on Telamin's terms
instead of the AGPL's. Commercial licences and support: see [telamin.com/licensing](https://telamin.com/licensing/).

