## 2.5.2 ##
* Core: added long polling of endpoint discovery, it is used automatically when the server returns a snapshot hash
* Core: updated ydb-proto-api to 1.11.0
* Core: DEADLINE_EXCEEDED gRPC statuses are logged at debug level
* Query: allowed null operation name in SessionRetryContext, retry metrics are reported without `operation.name` attribute
* Table: allowed null operation name in SessionRetryContext, retry metrics are reported without `operation.name` attribute
* Table/Query: removed canceled or timed-out session acquires from the waiting queue immediately

## 2.5.1 ##
* Core: added opt-in PRIMARY/PROMOTED Bridge pile preference with synchronized-pile fallback
* Core: added Meter histograms with explicit bucket boundaries, OpenTelemetryMeter uses OpenTelemetry database latency boundaries by default
* Core: added GrpcTransportBuilder.withChannelShutdownTimeout option
* Core: added backoff with jitter to background token refresh retries
* Core: updated metrics schema version to 0.3.0
* Query: added `ydb.client.retry.duration` and `ydb.client.retry.attempts` metrics and operation name to SessionRetryContext
* Table: added `ydb.client.retry.duration` and `ydb.client.retry.attempts` metrics and operation name to SessionRetryContext
* Topic: added partition key ranges to PartitionInfo

## 2.5.0 ##
* Core: upgraded to grpc-java v1.82.4
* Core: removed deprecated methods from GrpcTransportBuilder
* Core: share one SslContext between the channels
* Table: deprecated Session.executeScanQuery in favor of query service
* Table: added FloatVector embedding helper for Bytes parameters
* Table: added support of table attributes
* Topic: added support of RetryConfig to topic readers
* Topic: per-message processing in topic readers
* Topic: added option to control backpressure of reading
* Topic: fixed wrong seqNo processing
* Topic: stateful implementation of partition with ordering of control events
* Topic: added support of auto partitioning topics
* Topic: added metrics for readers and writers

## 2.4.12 ##
* Table: added support of JSON indexes to table descriptions

## 2.4.11 ##
* Table: fixed StackOverflow problem for the immediately released sessions

## 2.4.10 ##
* OAuth2: updated jwt dependency version
* Tests: removed direct dependency to jackson
* Core: fixed priority picker null location
* Topic: moved registerCodec method from TopicClient to TopicClient.Builder
* Core: fixed discovery wait ready time units
* Core: fixed background identity interrupt

## 2.4.9 ##
* Query: Added support of StrictSerializable transaction level
* Core: Make SDK tracer span current around gRPC newCall
* Core: added attribute 'reason' to session 'closed' metric

## 2.4.8 ##
* Query: added support of READ_COMMITTED_RW
* Table: added utility to generate UUID keys
* Core: added observability for Tracer and Meter usage

## 2.4.7 ##
* Query: fixed transaction id resetting
* Table: fixed processing of canceled future in WaitingQueue

## 2.4.6 ##
* Topic: fixed reading without consumer

## 2.4.5 ##
* Topic: fixed topic's direct write implementation
* Topic: fixed deadlock between MessageCommitter/SessionBase
* Table: fixed StoragePool mapping for CreateTable
* Core: added experimental support of OTel metrics

## 2.4.4 ##
* Topic: fixed ReadPartitionSession closing
* Core: added method to customize x-build-info
* Coordination: added timeout for session init waiting

## 2.4.3 ##
* Topic: fixed lost onPartitionSessionClosed event

## 2.4.2 ##
* Topic: fixed idempotent writer behaviour
* Core: update BouncyCastle version

## 2.4.1 ##
* Core: added experimental support of OTel tracing
* Table: added support of SNAPSHOT_RW isolation level
* Query: fixed wrong type in ApacheArrowPartsHandler
* Query: session attach stream handles NodeShutdown and SessionShutdown hints
* Tests: added customization of GrpcTransport to JUnit4 & JUnit5 support
* Topic: replaced CommitterImpl by MessageCommitter
* Topic: updated read partition session implementation
* Topic: fixed commit hanging if commitOffset < readOffset
* Topic: new topic writers implementation
* Topic: replaced workinInProgress by SerialExecutor
* Topic: added TopicRetryableStream with support of RetryPolicy
* Topic: added support of RetryConfig to topic writers
* Topic: added support of direct write mode
* Topic: fixed CodecRegistry initialization without zstd-jni or lzo-core

## 2.4.0 ##
**API breaking change: tech.ydb.topic.decription.Codec became interface**
* Core: Upgrade to grpc-java v1.68.3
* Core: Upgrade to use slf4j2
* Core: Removed thread lock on the waiting of channel ready
* Core: Removed node pessimization on ResourceExhausted & DeadlineExceeded
* Core: Fixed deadlock on sync token updating
* Table: Fixed ResultSetReader inconsistency with next()/setRowIndex()
* Table: Updated PrimitiveValue.Bytes implementation
* Table: Added support of ApacheArrow for executeBulkUpsert
* Table: Added support of comparability to Value
* Topic: Added support of custom codecs
* Query: Removed @Experimental annotation on QueryClient
* Query: Added ScriptClient with support of long-life scripts
* Query: Added support of ApacheArrow for query execution
* Tests: Updated testcontainers to 2.0.3

## 2.3.35 ##
* Query: Fixed transaction id resetting

## 2.3.34 ##
* Table: Fixed StoragePool mapping for CreateTable
* Core: Added method to customize x-build-info

## 2.3.33 ##
* Topic: Fixed race between decoder and function that publishes messages to user

## 2.3.32 ##
* Topic: Added support of availabilityPeriod to AlterConsumerSettings
* Topic: Added partitionMaxInFlightBytes option to ReaderSettings
* Coordination: Fixed NPE on session stoping before connect

## 2.3.31 ##
* Topic: Added support of availabilityPeriod to topic consumer
* Topic: Added preferReady option to topic's control plane methods

## 2.3.30 ##
* Core: Added support of YDB custom headers
* Core: Added support for external scheduler usage
* Query: Fixed missed interface method for accessing QueryClient pool stats
* Tests: Added support of custom healthcheck to YdbDockerContainer

## 2.3.29 ##
* Table: Fixed data race in session pool
* Topic: Added an message decoder with limits of memory consumption

## 2.3.28 ##
* Table: Fixed session creation loop
* Core: Added validation of grpc context deadline before call execution

## 2.3.27 ##
* Topic: Prefer to use the ready channels for commitOffset method
* Topic: Added option includeStats to DescribeTopicSettings
* Tests: Added option to fail integration tests if test database is unavailable

## 2.3.26 ##
* Core: Bump org.bouncycastle:bcpkix-jdk18on from 1.78.1 to 1.79 by dependbot
* Query: Added support of SnapshotRW transaction level
* Query: Fixed NPE in DataQueryResults::getQueryStats

## 2.3.25 ##
* Core: Removed usage of default deadline for long grpc streams
* Query: Updated QueryStats class in QueryClient

## 2.3.24 ##
* Topic: Added stream id to SessionBase logs
* Table: Fixed describeTable() for table columns with default values

## 2.3.23 ##
* Topic: Added validation of a message size
* Table: Added support of raw proto data to executeDateQuery/readTable/bulkUpsert
* Query: Updated TableClient over QueryClient implementation, removed ProxedDataQueryResult

## 2.3.22 ##
* Core: Added endpoint address to GRPC-related errors
* Topic: Fixed deadlock on the client-side exception handling
* Table: Session pool service calls were isolated from grpc context

## 2.3.21 ##
* Query: Support QueryStats in QueryService-based TableClient wrapper
* Table: CreateTable with default value options
* Table: AlterTable supports index renaming
* Table: Fixed data race on stream result processing

## 2.3.20 ##
* Table: Fixed session status updating on stream calls
* Core: Added endpoint pessimization when CreateSession returns OVERLOADED

## 2.3.19 ##
* Core: Added isolated grpc context for discovery and attachStream methods
* Topic: Added support of message batching

## 2.3.18 ##
* Core: Added method addChannelInitializer
* Core: Hided token & passwords from trace logs
* Query: Added support of reading raw proto message
* Topic: Set max_active_partitions on topic creation
* Topic: Added statistic to WriteAck
* Topic: Fixed lost compression errors

## 2.3.17 ##
* Query: Fixed session status updating
* Topic: Fixed maxActivePartitions on topic creation
* Tests: Updated JUnit5 helper to avoid NPE
* Added devcontainer configuration

## 2.3.16 ##
* Core: Added option to control the grpc stream flow
* Table: Added Serializable to all values and types
* Topic: Fixed double compression of one message

## 2.3.15 ##

* Core: ResourceExhausted isn't pessimize the node
* Table: Added flag about default value in TableColumn
* Table: Added support of describeTableOptions
* Query: Fixed QueryReader.setRowIndex() & added tests
* Topic: Added max_active_partitions support to topic operations
* Topic: Added configuration for GrpcStreamRetrier ID
* Topic: Added equals & hashCode implementations for descriptions

## 2.3.14 ##

* Core: Removed mockito-inline from compile dependencies
* Core: Improved catching of RuntimeException in BaseGrpcTransport
* Table: Fixed support of extended date types in ProtoValue
* Query: Added support of concurrent_result_sets option
* Topic: Add equals() and hashCode() methods to topic description classes
* Topic: Fixed ErrorHandler behaviour
* Topic: Added support of readSessionId
* Topic: SyncWriter.flush() now throw Exception when previous task was failed
* Topic: Add functional interface support to ReadEventHandler
* Topic: Added support of auto-partitioning options to CreateTopic/AlterTopic
* Topic: Fix logger prefix for partition session log events and print correct consumer name

## 2.3.13 ##

* Topic: fixed reconnect after shutdown
* OAuth2 provider: fixed NPE

## 2.3.12 ##

* Table: added validation of entry type in describeTable method
* Table: added onLimit method for retryable exceptions
* Topic: removed test dependency
* Topic: improved support of LZO compression
* Query: added support of pool_id
* Core: prevent virtual thread deadlocks by replacing synchronized blocks
* Tests: fixed test connecting with IBM jdk

## 2.3.11 ##

* Scheme: added more simple api for describeDirectory and listDirectory
* Table: added resolvedTimestampsInterval to changefeed description

## 2.3.10 ##

* Table: supported Date32, Datetime64, Timestamp64, Interval64 types
* Table: added support of StoreType and not null columns in column tables
* Tests: fixed JDK 21 build & tests
* Topics: added support of write acks during transactions

## 2.3.9 ##

* Core: fixed unit tests on MacOS
* Table: added changefeeds to result of describeTable method
* Query: fixed commit flag for executeDataQueryAndCommit
* Topics: improved logging for topic reader & writer
* Topics: added simple handler for topic's internal retryable streams

## 2.3.8 ##

* Topics: Added traceId for topic strems
* Tests: Added kafka port to ydb test container
* Table: Added support of special +Inf/-Inf values in non default decimal types
* Table: Fixed PrimitiveValue.newTimestamp method

## 2.3.7 ##

* Core: improved logging in BaseGrpcTrasnport and GrpcChannel
* Topic: improved logging level in ReaderImpl

## 2.3.6 ##

* Core: add TCP_NODELAY and keepAliveWithoutCalls by default

## 2.3.5 ##

* Query: fix NPE for transaction id handling
* Core: added environment auth provider with runtime class loading
* Core: replaced synchronized blocks with ReentrantLocks in YdbDiscovery
* Topic: use NoFinalizer Zstd IO streams for topic encoder
* Topic: replaced synchronized blocks with ReentrantLocks

## 2.3.4 ##

* Tests: enabled column tables in default YDB docker config
* Topic: fixed typo in CommitOffsetSettings

## 2.3.3 ##

* Topic: added method describeConsumer
* Query: fixed transaction closing after stream canceling
* Query: fixed multistatement reading in QueryReader
* Tests: added support of YDB_FEATURE_FLAGS option
* Table: depractred getUuidHigh/getUuidLow methods for UUID type
* Table: fixed Inf/-Inf/NaN values in DecimalType

## 2.3.2 ##

* Topic: fixed NoSuchElementException when using the DirectExecutorService as compressionExecutor
* Core: added support for using ip address in discovery response

## 2.3.1 ##

* Query: added removing of query session if client cancelled query
* Core: increased default timeouts of shutdown
* Core: fixed work with grpc-netty instead of grpc-netty-shaded

## 2.3.0 ##

* Core: fixed JWT token parser
* Query: updated TableClient implementation

## 2.2.11 ##

* Table: Add unique index support
* Table: Updated table TTL implementation

## 2.2.10 ##

* Core: fixed infinite wainting for grpc channel ready state after reconnect

## 2.2.9 ##

* Query: added TableClient implementation
* Topics: fixed race condition on AsyncReaderImpl.shutdown()

## 2.2.8 ##

* Core: discovery errors log level changed to WARN instead of ERROR
* Topics: added handling of the unexpected exceptions in the client callbacks

## 2.2.7 ##

* Query: fixed NPE in QueryStream implementation
* OAuth2 provider: added support of mode with config file

## 2.2.6 ##

* Table: added support of NullType & PgType
* Core: improved grpc calls logging
* Query: added support of warning issues

## 2.2.5 ##

* Core: fixed work with ready operations

## 2.2.4 ##

* Core: fixed operations canceling and forgeting

## 2.2.3 ##

* Added modele with OAuth2 token exchange auth provider
* Core: added allocation-free helper for Result extraction
* Exports: add methods to find existing operations

## 2.2.2 ##

* Core: added option to configure transport initialization mode
* Tests: added option to use isolate docker environment

## 2.2.1 ##

* Topics: fix unordered reading in case of user errors
* Core: fixed non optional dependency of grpc-netty

## 2.2.0 ##

* Updated implementation of CoordinationService
* Added module for QueryService
* Added module for ExportService
* Added common module with basic interfaces for transactions and retries
* Core: Added basic support of long operations
* Core: Added support for tracing requests with id
* Table: Added readRows operation in table service
* Topics: Added support of transaction between tables and topics

## 2.1.13 ##

* Coordination: fixed timeout for coordination session

## 2.1.12 ##

* Test common: Changed visibility of YdbDockerContainer
* Core: Added async helpers to build the future chains

## 2.1.11 ##

* Transports: Add option withGrpcKeepAliveTime to enable grpc keep-alives
* Table: Fixed creation and altering of dataColumns indexes in createTable/alterTable
* Upgraded version of yc-auth to avoid jackson-databind vulnerability

## 2.1.10 ##

* Topics: Added message metadata support
* Topics: Added support for reading without a consumer
* Topics: Fixed a bug where onReaderClosed was not called on async reader shutdown
* Topics: Small logging improvements
* Added batch limit support for readTable

## 2.1.9 ##

* Topics: Fixed a bug where first commit was not getting commitResponse if a user had sent a custom StartPartitionSessionResponse
* Topics: Enhanced writer logging

## 2.1.8 ##

* Topics: Added DeferredCommitter class to group several read commits into one or just defer each commit without holding data reference
* Topics: Added onCommitResponse callback for AsyncReader to subscribe to server event directly and control commits more efficiently
* Topics: Removed usage of ForkJoinPool.commonPool()
* Table: Fixed typo in SessionPoolStats

## 2.1.7 ##

* Topics: Rethrow IO exceptions to user handlers while decoding messages
* Topics: Tie partition sessions to streams

## 2.1.6 ##

* Topics: Fixed a bug where topic writer / reader init() future was not completed under certain conditions
* Topics: Memory usage is now managed in topic reader within each session separately

## 2.1.5 ##

* GrpcTransport: Added async initialization
* GrpcTransport: Increased default timeout of the initialization waiting
* Topics: Added partitionId to StopPartitionSessionEvent
* Topics: Fixed a bug where Writer could end up receiving errors from server in a loop on restarts.
* Topics: Fixed a bug where not all errors were retried by Readers and Writers
* Topics: SyncReader refactored which also fixed possible memory leaks in it
* Topics: Fixed a bug where Writer.init future was not completed on shutdown
* Topics: Fixed a bug where Readers and Writers were not shutdown after closing transport they were using
* Topics: AsyncReader is now shutdown on any unhandled exception in user callback

## 2.1.4 ##

* Fixed partition session graceful shutdown
* Increased default timeouts for GrcpTransport
* Fixed NPE on empty discovery result

## 2.1.3 ##

* Enhanced message commit logging

## 2.1.2 ##

* Added withDiscoveryTimeout to GrpcTransportBuilder
* Added query statistics to DataQueryResult
* Fixed topic reader hang-up on server restart

## 2.1.1 ##

* Added commitOffset method to topic service
* Updated class Changefeed - added fields inititialScan, virtualTimestamps and retentionPeriod
* Added method executeReadTable with support of virtual timestamps
* Fixed session leaks if to cancel future from session pool
* Added addtional session pool metrics

## 2.1.0 ##

* Added config for GRPC compression
* Added Coordination Service API support
* Added Topic API support
* Added support detect local dc
* Support creating asynchronous index in createTable and describeTable
* New api for streamable requests
* Fixed default timeout for readTable
* Fixed exponential backoff calculation
* Fixed null values for Result.success
* Fixed bug of channels closing
* Changed default load balancer policy from pick_first to round_robin
* Added config for channel connect timeout
* Fixed discard of UnexpectedResultException causes
* All periodic tasks have been moved to unite scheduled executor service
* Added support of integration tests for JUnit4 and JUnit5
* Added bom module to simplify the import of SDK and its dependencies
* SchemeClient has been moved to its own module
* API of authentication providers has been separated into a detached module with its own versioning
* Removed unnecessary parameter EndpointsDiscoveryPeriod from GrpcTransportBuilder
* Fixed serialization/deserialization of inner optional types
* Added copyTables() consistent multi-table copy operation to the Session

## 2.0.1 ##

* Fixed broken sessions handling in the session pool

## 2.0.0 ##

* Added SnapshotRO trasaction level
* Added static credentials support
* New lock-free session pool
* New grpc transport with client-side balancing
* Clean api of YDB  types and values
* Removed inconcistent methods of Session and TableClient

## 1.14.5 ##

* Fixed casting for Decimal with scale

## 1.14.4 ##

* Added support of not null columns in TableDescription

## 1.14.3 ##

* Added request's costInfo to all operations

## 1.14.2 ##

* Remove use common FJ

## 1.14.1 ##

* Added support of server-side session balancer
* Added support of session graceful shutdown

## 1.14.0 ##

* Bind session to server node it was created at

## 1.13.8 ##

* Added support of changefeeds to alterTable

## 1.13.7 ##

* Added regular re-discovery for new YDB transport implementation
* Added node pessimization on receiving transport error in new YDB transport implementation

## 1.13.6 ##

* Added reportCostInfo flag to RequestSettings
* Added costInfo to DataQueryResult

## 1.13.5 ##

* Use cached version of IAM Auth Provider

## 1.13.4 ##

* Fix some issues in session pool

## 1.13.3 ##

* Added QueryStatsCollection.Mode parameter to ExecuteDataQuerySettings

## 1.13.2 ##

* Use TableDescription.getPartitioningSettings() by default, mark CreateTableSettings.getPartitioningSettings() deprected

## 1.13.1 ##

* Added data columns (for covered indexes) to TableDescription

## 1.13.0 ##

* Upgrade to use java-grpc 1.43.2

## 1.12.2 ##

* PreferNearestLoadBalancer and RandomChoiceLoadBalancer merged to YdbLoadBalancer
* Fixed problems with java-grpc > 1.26.x

## 1.12.1 ##

* Fixed PreferNearestLoadBalancer

## 1.12.0 ##

* Added YDB transport implementation (YDB_TRANSPORT_IMPL). Grpc transport implementation (GRPC_TRANSPORT_IMPL) is still used by default.
New transport implementation doesnt have noticable advantages over grpc implementation yet. But it makes room for some further improvements.

## 1.11.6 ##

* Removed internal proto files

## 1.11.5 ##

* Added module protobuf-api with proto files

## 1.11.4 ##

* Fix grpc-netty-shaded dependency

## 1.11.3 ##

* Removed double byte copy for getString(Charset charset)
* Added termination waiting for GrpcTransport

## 1.11.2 ##

* Fixed Netty TLS on JDK8 builds

## 1.11.1 ##

* Additional timing logs for Session

## 1.11.0 ##

* Added minPartitionsCount and maxPartitionsCount to PartitioningSettings
* Added PartitioningSettings and PartitionStats to describeTable result

## 1.10.11 ##

* Fix unwrapped CompletionException for getOrCreateSession

## 1.10.10 ##

* Fix retries counter in SessionRetryContext

## 1.10.9 ##

* Extended logging for Session and SessionRetryContext

## 1.10.8 ##

* Add URL Shortener demo application

## 1.10.7 ##

* Reuse HashedWheelTimer in GrpcOperationTray

## 1.10.6 ##

* Add JUnit tests with testcontainer support
* Add bulk upsert example

## 1.10.5 ##

* Lowered logging level for some messages.

## 1.10.4 ##

* Discovery host resolve check was softened. Now at least 1/2 resolved hosts of all that discovery returned is considered as a success resolve. This prevents from failing requests when some hosts can not be resolved.

## 1.10.3 ##

* Added logging for locks in session pool.

## 1.10.2 ##

* Added idempotent flag for SessionRetryContext which mark an operation as retryable.

## 1.10.1 ##

* Added public method tryToConnect() for GrpcTransport allowing to add any logic in case of connection timeout or other errors.

## 1.10.0 ##

* Added DiscoveryMode for GrpcTransport. SYNC mode is used by default, which means GRPCTransport will lock on constructor until grpc channel will be connected. This should improve session balancing on start with high load. It should also reduce latency of first requests.

## 1.9.3 ##

* Fix String comparsion in CloudAuthHelper.

## 1.9.2 ##

* Endpoint re-discovery now launches periodically as intended.

## 1.9.1 ##

* All timers are now stopped on shutdown so the application should stop immediately.

## 1.9.0 ##

* Added Random choice load balancer which is now used by default instead of round robin load balancer.

## 1.8.4 ##

* Use a bit more modern GRPC name resolver factory API to facilitate GRPC implementation upgrades downstream.

## 1.8.3 ##

* Added connection string support.

## 1.8.2 ##

* Added CloudAuthProvider for cloud authentication with environment variables.

## 1.8.1 ##

* Added AlterLogTable to ydb_logstore_v1.proto.

## 1.8.0 ##

* Added fast backoff settings to SessionRetryContext. ABORTED and UNAVAILABLE status codes are retried with fast backoff now.

## 1.7.10 ##

* Update junit from 4.12 to 4.13.1.
* Update protobuf from 3.6.1 to 4.15.6.

## 1.7.9 ##

* Disabling client query cache does not disable server-side query cache anymore.

## 1.7.8 ##

* Start initial changelog.
