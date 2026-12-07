package io.github.bohdanrakov.component;

import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.jayway.jsonpath.JsonPath;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import io.github.bohdanrakov.dtos.StorageDTO;
import io.github.bohdanrakov.events.ResourceStoredEventPublisher;
import io.github.bohdanrakov.models.MP3File;
import io.github.bohdanrakov.models.StorageType;
import io.github.bohdanrakov.repositories.MP3FileRepository;
import io.github.bohdanrakov.services.StorageServiceCallerService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketAlreadyExistsException;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static io.github.bohdanrakov.component.CucumberSpringConfiguration.PERMANENT_BUCKET;
import static io.github.bohdanrakov.component.CucumberSpringConfiguration.STAGING_BUCKET;
import static io.github.bohdanrakov.component.CucumberSpringConfiguration.songServiceStub;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ResourceSteps {

    private static final MediaType AUDIO_MPEG = MediaType.parseMediaType("audio/mpeg");

    @LocalServerPort
    private int port;

    @Value("${storage.service.stub.staging.path}")
    private String stagingPath;

    @Value("${storage.service.stub.permanent.path}")
    private String permanentPath;

    @Autowired
    private MP3FileRepository mp3FileRepository;

    @Autowired
    private S3Client s3Client;

    @Autowired
    private StorageServiceCallerService storageServiceCallerService;

    @Autowired
    private ResourceStoredEventPublisher resourceStoredEventPublisher;

    private ResponseEntity<byte[]> lastResponse;
    private final List<Long> uploadedIds = new ArrayList<>();

    @Given("resource storage is empty")
    public void resourceStorageIsEmpty() {
        mp3FileRepository.deleteAll();
        for (String bucket : List.of(STAGING_BUCKET, PERMANENT_BUCKET)) {
            createBucketIfMissing(bucket);
            getS3Keys(bucket).forEach(key -> s3Client.deleteObject(b -> b.bucket(bucket).key(key)));
        }
        songServiceStub.resetAll();

        clearInvocations(resourceStoredEventPublisher, storageServiceCallerService);
        when(storageServiceCallerService.getStorage(StorageType.STAGING))
                .thenReturn(new StorageDTO(1L, StorageType.STAGING, STAGING_BUCKET, stagingPath));
        when(storageServiceCallerService.getStorage(StorageType.PERMANENT))
                .thenReturn(new StorageDTO(2L, StorageType.PERMANENT, PERMANENT_BUCKET, permanentPath));
    }

    @Given("song-service accepts metadata deletion")
    public void songServiceAcceptsMetadataDeletion() {
        songServiceStub.stubFor(delete(urlPathEqualTo("/songs")).willReturn(okJson("{\"ids\":[]}")));
    }

    @Given("{string} has been uploaded {int} times")
    public void fileHasBeenUploadedTimes(String fileName, int times) {
        for (int i = 0; i < times; i++) {
            iUploadFileAs(fileName, AUDIO_MPEG.toString());
            assertThat(lastResponse.getStatusCode().value()).isEqualTo(200);
            uploadedIds.add(readLong("$.id"));
        }
    }

    @When("I upload {string} as {string}")
    public void iUploadFileAs(String fileName, String contentType) {
        upload(readResource(fileName), contentType);
    }

    @When("I upload the text {string} as {string}")
    public void iUploadTextAs(String text, String contentType) {
        upload(text.getBytes(UTF_8), contentType);
    }

    @When("I request resource {string}")
    public void iRequestResource(String id) {
        lastResponse = exchange(client().get().uri("/resources/{id}", id));
    }

    @When("I delete the uploaded resources together with id {long}")
    public void iDeleteUploadedResourcesTogetherWith(long unknownId) {
        String ids = uploadedIds.stream().map(String::valueOf).collect(Collectors.joining(",")) + "," + unknownId;
        lastResponse = exchange(client().delete()
                .uri(uriBuilder -> uriBuilder.path("/resources").queryParam("id", ids).build()));
    }

    @Then("the response status is {int}")
    public void theResponseStatusIs(int status) {
        assertThat(lastResponse.getStatusCode().value()).isEqualTo(status);
    }

    @Then("the response contains a resource id")
    public void theResponseContainsAResourceId() {
        long id = readLong("$.id");
        assertThat(id).isPositive();
        uploadedIds.add(id);

        MP3File stored = mp3FileRepository.findById(id).orElseThrow();
        assertThat(stored.getState()).isEqualTo(StorageType.STAGING);
        assertThat(stored.getBucket()).isEqualTo(STAGING_BUCKET);
        assertThat(stored.getS3Key()).startsWith(stagingPath + "/");
        assertThat(getS3Keys(STAGING_BUCKET)).containsExactly(stored.getS3Key());
    }

    @Then("the stored resource can be downloaded and is identical to {string}")
    public void theStoredResourceCanBeDownloaded(String fileName) {
        iRequestResource(uploadedIds.getFirst().toString());

        assertThat(lastResponse.getStatusCode().value()).isEqualTo(200);
        assertThat(lastResponse.getHeaders().getContentType()).isEqualTo(AUDIO_MPEG);
        assertThat(lastResponse.getBody()).isEqualTo(readResource(fileName));
    }

    @Then("a resource stored event with that id is published")
    public void aResourceStoredEventIsPublished() {
        verify(resourceStoredEventPublisher).sendResourceStoredEvent(uploadedIds.getFirst());
    }

    @Then("nothing is stored and no event is published")
    public void nothingIsStoredAndNoEventIsPublished() {
        assertThat(mp3FileRepository.count()).isZero();
        assertThat(getS3Keys(STAGING_BUCKET)).isEmpty();
        verify(resourceStoredEventPublisher, never()).sendResourceStoredEvent(anyLong());
    }

    @Then("the response lists only the uploaded ids")
    public void theResponseListsOnlyTheUploadedIds() {
        List<Number> deletedIds = JsonPath.read(responseBody(), "$.ids");
        assertThat(deletedIds).map(Number::longValue).containsExactlyInAnyOrderElementsOf(uploadedIds);
        assertThat(mp3FileRepository.count()).isZero();
        assertThat(getS3Keys(STAGING_BUCKET)).isEmpty();
        assertThat(getS3Keys(PERMANENT_BUCKET)).isEmpty();
    }

    @Then("song-service was asked to delete metadata for the uploaded ids")
    public void songServiceWasAskedToDeleteMetadata() {
        List<LoggedRequest> requests = songServiceStub.findAll(deleteRequestedFor(urlPathEqualTo("/songs")));
        assertThat(requests).hasSize(1);
        String requestedIds = requests.getFirst().queryParameter("id").firstValue();
        assertThat(Arrays.stream(requestedIds.split(",")).map(Long::valueOf).toList())
                .containsExactlyInAnyOrderElementsOf(uploadedIds);
    }

    private void upload(byte[] content, String contentType) {
        lastResponse = exchange(client().post()
                .uri("/resources")
                .contentType(MediaType.parseMediaType(contentType))
                .body(content));
    }

    private static ResponseEntity<byte[]> exchange(RestClient.RequestHeadersSpec<?> request) {
        return request.retrieve()
                .onStatus(status -> true, (req, res) -> { })
                .toEntity(byte[].class);
    }

    private RestClient client() {
        return RestClient.create("http://localhost:" + port);
    }

    private long readLong(String jsonPath) {
        return JsonPath.<Number>read(responseBody(), jsonPath).longValue();
    }

    private String responseBody() {
        return new String(Objects.requireNonNull(lastResponse.getBody()), UTF_8);
    }

    private static byte[] readResource(String fileName) {
        try (InputStream in = ResourceSteps.class.getResourceAsStream("/" + fileName)) {
            return Objects.requireNonNull(in).readAllBytes();
        } catch (IOException ex) {
            throw new RuntimeException(ex);
        }
    }

    private void createBucketIfMissing(String bucket) {
        try {
            s3Client.createBucket(b -> b.bucket(bucket));
        } catch (BucketAlreadyExistsException | BucketAlreadyOwnedByYouException ex) {
        }
    }

    private List<String> getS3Keys(String bucket) {
        return s3Client.listObjectsV2(b -> b.bucket(bucket)).contents().stream()
                .map(S3Object::key)
                .toList();
    }
}
