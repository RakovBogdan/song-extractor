package io.github.bohdanrakov.services;

import io.github.bohdanrakov.dtos.MP3FileDTO;
import io.github.bohdanrakov.dtos.StorageDTO;
import io.github.bohdanrakov.events.ResourceStoredEventPublisher;
import io.github.bohdanrakov.exceptions.MP3FileUnparsableException;
import io.github.bohdanrakov.models.MP3File;
import io.github.bohdanrakov.models.StorageType;
import io.github.bohdanrakov.repositories.MP3FileRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = "eureka.client.enabled=false")
@Testcontainers
class MP3StorageServiceIntegrationTest {

    private static final String STAGING_BUCKET = "staging-mp3-storage";
    private static final String PERMANENT_BUCKET = "permanent-mp3-storage";
    private static final String RESOURCE_PROCESSED_DESTINATION = "exchange-resource-processed";

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgresqlContainer = new PostgreSQLContainer("postgres:17-alpine")
            .withCopyFileToContainer(MountableFile.forHostPath("../init-scripts/resource-db/init.sql"),
                    "/docker-entrypoint-initdb.d/init.sql");

    @Container
    @ServiceConnection
    static RabbitMQContainer rabbitMQContainer = new RabbitMQContainer("rabbitmq:4-management-alpine");

    @Container
    static LocalStackContainer localstackContainer =
            new LocalStackContainer(DockerImageName.parse("localstack/localstack:4")).withServices("s3");

    private static S3Client s3TestClient;
    private static byte[] mp3Content;

    @Autowired
    private MP3StorageService mp3StorageService;

    @Autowired
    private MP3FileRepository mp3FileRepository;

    @Autowired
    private StreamBridge streamBridge;

    @MockitoSpyBean
    private ResourceStoredEventPublisher resourceStoredEventPublisher;

    @MockitoBean
    private SongServiceCallerService songServiceCallerService;

    @MockitoBean
    private StorageServiceCallerService storageServiceCallerService;

    @Value("${storage.service.stub.staging.path}")
    private String stagingPath;

    @Value("${storage.service.stub.permanent.path}")
    private String permanentPath;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("aws.s3.url", () -> localstackContainer.getEndpoint().toString());
        registry.add("aws.s3.region", localstackContainer::getRegion);
        registry.add("aws.accessKeyId", localstackContainer::getAccessKey);
        registry.add("aws.secretAccessKey", localstackContainer::getSecretKey);

        registry.add("storage.service.stub.staging.bucket", () -> STAGING_BUCKET);
        registry.add("storage.service.stub.permanent.bucket", () -> PERMANENT_BUCKET);
    }

    @BeforeAll
    static void before() throws IOException {
        s3TestClient = S3Client.builder()
                .endpointOverride(localstackContainer.getEndpoint())
                .region(Region.of(localstackContainer.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(localstackContainer.getAccessKey(), localstackContainer.getSecretKey())))
                .forcePathStyle(true)
                .build();
        s3TestClient.createBucket(b -> b.bucket(STAGING_BUCKET));
        s3TestClient.createBucket(b -> b.bucket(PERMANENT_BUCKET));

        try (InputStream in = MP3StorageServiceIntegrationTest.class.getResourceAsStream("/sample.mp3")) {
            mp3Content = Objects.requireNonNull(in).readAllBytes();
        }
    }

    @AfterAll
    static void after() {
        s3TestClient.close();
    }

    @BeforeEach
    void resetState() {
        mp3FileRepository.deleteAll();
        emptyBucket(STAGING_BUCKET);
        emptyBucket(PERMANENT_BUCKET);

        when(storageServiceCallerService.getStorage(StorageType.STAGING))
                .thenReturn(new StorageDTO(1L, StorageType.STAGING, STAGING_BUCKET, stagingPath));
        when(storageServiceCallerService.getStorage(StorageType.PERMANENT))
                .thenReturn(new StorageDTO(2L, StorageType.PERMANENT, PERMANENT_BUCKET, permanentPath));
    }

    @Test
    void storeMP3FilePutsFileIntoStagingAndPublishesStoredEvent() {
        Long id = mp3StorageService.storeMP3File(mp3Content);

        MP3File stored = mp3FileRepository.findById(id).orElseThrow();
        assertThat(stored.getState()).isEqualTo(StorageType.STAGING);
        assertThat(stored.getBucket()).isEqualTo(STAGING_BUCKET);
        assertThat(stored.getS3Key()).startsWith(stagingPath + "/");
        assertThat(getS3Object(STAGING_BUCKET, stored.getS3Key())).isEqualTo(mp3Content);
        assertThat(getS3Keys(PERMANENT_BUCKET)).isEmpty();

        verify(storageServiceCallerService).getStorage(StorageType.STAGING);
        verify(resourceStoredEventPublisher).sendResourceStoredEvent(id);
    }

    @Test
    void nonMP3FilesAreRejectedWithNoSideEffects() {
        byte[] notMp3 = "nonMP3Content".getBytes(UTF_8);

        assertThatThrownBy(() -> mp3StorageService.storeMP3File(notMp3))
                .isInstanceOf(MP3FileUnparsableException.class);

        assertThat(mp3FileRepository.count()).isZero();
        assertThat(getS3Keys(STAGING_BUCKET)).isEmpty();
        verify(storageServiceCallerService, never()).getStorage(StorageType.STAGING);
        verify(resourceStoredEventPublisher, never()).sendResourceStoredEvent(anyLong());
    }

    @Test
    void ifMessagingFailsRollbackOfStorageIsPerformed() {
        doThrow(new IllegalStateException())
                .when(resourceStoredEventPublisher).sendResourceStoredEvent(anyLong());

        assertThatThrownBy(() -> mp3StorageService.storeMP3File(mp3Content))
                .isInstanceOf(IllegalStateException.class);

        assertThat(mp3FileRepository.count()).isZero();
        assertThat(getS3Keys(STAGING_BUCKET)).isEmpty();
    }

    @Test
    void moveToPermanentStorageMovesFileFromStagingToPermanent() {
        Long id = mp3StorageService.storeMP3File(mp3Content);
        String stagingKey = mp3FileRepository.findById(id).orElseThrow().getS3Key();

        mp3StorageService.moveToPermanentStorage(id);

        assertMovedToPermanent(id, stagingKey);
    }

    @Test
    void resourceProcessedEventTriggersMoveToPermanentStorage() {
        Long id = mp3StorageService.storeMP3File(mp3Content);
        String stagingKey = mp3FileRepository.findById(id).orElseThrow().getS3Key();

        assertThat(streamBridge.send(RESOURCE_PROCESSED_DESTINATION, id)).isTrue();

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(mp3FileRepository.findById(id).orElseThrow().getState())
                        .isEqualTo(StorageType.PERMANENT));
        assertMovedToPermanent(id, stagingKey);
    }

    @Test
    void moveToPermanentStorageIsNoOpForFileAlreadyInPermanentStorage() {
        Long id = mp3StorageService.storeMP3File(mp3Content);
        mp3StorageService.moveToPermanentStorage(id);
        MP3File afterFirstMove = mp3FileRepository.findById(id).orElseThrow();
        clearInvocations(storageServiceCallerService);

        mp3StorageService.moveToPermanentStorage(id);

        MP3File afterSecondMove = mp3FileRepository.findById(id).orElseThrow();
        assertThat(afterSecondMove.getBucket()).isEqualTo(afterFirstMove.getBucket());
        assertThat(afterSecondMove.getS3Key()).isEqualTo(afterFirstMove.getS3Key());
        assertThat(getS3Keys(PERMANENT_BUCKET)).containsExactly(afterFirstMove.getS3Key());
        verify(storageServiceCallerService, never()).getStorage(StorageType.PERMANENT);
    }

    @Test
    void moveToPermanentStorageIsNoOpForMissingResource() {
        mp3StorageService.moveToPermanentStorage(999_999L);

        assertThat(mp3FileRepository.count()).isZero();
        assertThat(getS3Keys(PERMANENT_BUCKET)).isEmpty();
        verify(storageServiceCallerService, never()).getStorage(StorageType.PERMANENT);
    }

    @Test
    void getMP3FileReadsContentFromCurrentBucket() {
        Long stagingId = mp3StorageService.storeMP3File(mp3Content);
        Long permanentId = mp3StorageService.storeMP3File(mp3Content);
        mp3StorageService.moveToPermanentStorage(permanentId);

        MP3FileDTO fromStaging = mp3StorageService.getMP3File(stagingId);
        MP3FileDTO fromPermanent = mp3StorageService.getMP3File(permanentId);

        assertThat(fromStaging.byteContent()).isEqualTo(mp3Content);
        assertThat(fromPermanent.byteContent()).isEqualTo(mp3Content);
    }

    @Test
    void deleteMP3FilesRemovesFilesFromBothStagingAndPermanentBuckets() {
        Long staging = mp3StorageService.storeMP3File(mp3Content);
        Long permanent = mp3StorageService.storeMP3File(mp3Content);
        mp3StorageService.moveToPermanentStorage(permanent);

        List<Long> deleted = mp3StorageService.deleteMP3FilesById(staging + "," + permanent + ",999999");

        assertThat(deleted).containsExactlyInAnyOrder(staging, permanent);
        assertThat(mp3FileRepository.count()).isZero();
        assertThat(getS3Keys(STAGING_BUCKET)).isEmpty();
        assertThat(getS3Keys(PERMANENT_BUCKET)).isEmpty();
        verify(songServiceCallerService).deleteSongMetadata(
                argThat(ids -> ids.size() == 2 && ids.containsAll(List.of(staging, permanent))));
    }

    private void assertMovedToPermanent(Long id, String stagingKey) {
        MP3File moved = mp3FileRepository.findById(id).orElseThrow();
        String fileName = stagingKey.substring(stagingKey.lastIndexOf('/') + 1);

        assertThat(moved.getState()).isEqualTo(StorageType.PERMANENT);
        assertThat(moved.getBucket()).isEqualTo(PERMANENT_BUCKET);
        assertThat(moved.getS3Key()).isEqualTo(permanentPath + "/" + fileName);
        assertThat(getS3Object(PERMANENT_BUCKET, moved.getS3Key())).isEqualTo(mp3Content);
        assertThat(getS3Keys(STAGING_BUCKET)).doesNotContain(stagingKey);
    }

    private static byte[] getS3Object(String bucket, String key) {
        return s3TestClient.getObjectAsBytes(b -> b.bucket(bucket).key(key)).asByteArray();
    }

    private static List<String> getS3Keys(String bucket) {
        return s3TestClient.listObjectsV2(b -> b.bucket(bucket)).contents().stream()
                .map(S3Object::key)
                .toList();
    }

    private static void emptyBucket(String bucket) {
        getS3Keys(bucket).forEach(key -> s3TestClient.deleteObject(b -> b.bucket(bucket).key(key)));
    }
}
