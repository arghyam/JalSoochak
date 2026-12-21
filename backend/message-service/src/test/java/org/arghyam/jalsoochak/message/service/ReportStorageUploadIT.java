package org.arghyam.jalsoochak.message.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.arghyam.jalsoochak.message.channel.provider.ReportDeliveryMode;
import org.arghyam.jalsoochak.message.config.StorageConfig;
import org.arghyam.jalsoochak.message.config.StorageProperties;
import org.arghyam.jalsoochak.message.dto.DailyReportKpis;
import org.arghyam.jalsoochak.message.dto.ReportSchemeRow;
import org.arghyam.jalsoochak.message.dto.WeeklyReportKpis;
import org.arghyam.jalsoochak.message.report.DefaultReportLayouts;
import org.arghyam.jalsoochak.message.report.ResolvedReportLayout;
import org.arghyam.jalsoochak.message.report.catalog.ReportKind;
import org.arghyam.jalsoochak.message.report.render.LayoutPdfRenderer;
import org.arghyam.jalsoochak.message.report.render.ReportFormats;
import org.arghyam.jalsoochak.message.storage.ObjectStorageService;
import org.arghyam.jalsoochak.message.storage.ReportPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Integration test: renders the water-report PDFs and uploads them through the storage port to a
 * throwaway S3-compatible store started via Testcontainers — no Kafka, Postgres or WhatsApp provider.
 * Requires Docker.
 *
 * <p>Covers the half of the contract a mocked S3 client cannot: that a missing bucket is detected
 * and created, that a folder-structured object key survives the round trip as a real path, and that
 * the URL handed onward addresses the object that was actually stored. The clients and the
 * {@link ReportPublisher} are built by {@link StorageConfig}, so the path-style wiring a non-AWS store
 * needs is exercised too. The external delivery store is a second bucket on the same server.</p>
 */
@Testcontainers
class ReportStorageUploadIT {

    /** The image's default root credentials. */
    private static final String CREDENTIAL = "minioadmin";
    /** Pre-created, as the real one must be: the publisher never creates the delivery bucket. */
    private static final String DELIVERY_BUCKET = "report-delivery";
    private static final String UUID_SEGMENT = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";

    private static final DefaultReportLayouts LAYOUTS = new DefaultReportLayouts(new ObjectMapper());

    /** The built-in layout for the role, with the settings a tenant without its own config gets. */
    private static ResolvedReportLayout builtIn(ReportKind kind, String role, String supportPhone) {
        return new ResolvedReportLayout(LAYOUTS.builtIn(kind, role).orElseThrow(), ReportFormats.defaults(),
                "https://jalsoochak.jjmbrain.in/staff/", supportPhone);
    }

    @Container
    static final GenericContainer<?> STORE =
            new GenericContainer<>(DockerImageName.parse("minio/minio:latest"))
                    .withExposedPorts(9000)
                    .withCommand("server /data")
                    .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000));

    @TempDir
    Path tempDir;

    private S3Client s3Client;
    private ObjectStorageService storage;
    private ReportPublisher publisher;

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setEnabled(true);
        props.setEndpoint(endpoint());
        props.setAccessKey(CREDENTIAL);
        props.setSecretKey(CREDENTIAL);
        props.setPublicBaseUrl(endpoint());
        StorageProperties.Delivery delivery = props.getDelivery();
        delivery.setEnabled(true);
        delivery.setEndpoint(endpoint());
        delivery.setRegion("us-east-1");
        delivery.setAccessKey(CREDENTIAL);
        delivery.setSecretKey(CREDENTIAL);
        delivery.setBucket(DELIVERY_BUCKET);
        delivery.setPublicBaseUrl(endpoint());
        StorageConfig config = new StorageConfig();
        s3Client = config.s3Client(props);
        storage = config.objectStorageService(s3Client, props);
        publisher = config.reportPublisher(storage, props);
        storage.ensureBucket(DELIVERY_BUCKET);
    }

    @AfterEach
    void tearDown() throws Exception {
        publisher.close();
        s3Client.close();
    }

    private static String endpoint() {
        return "http://" + STORE.getHost() + ":" + STORE.getMappedPort(9000);
    }

    @Test
    void generatesTheDailyReportAndUploadsItUnderItsRoleAndDateFolder() throws Exception {
        DailyReportPdfService pdfService = new DailyReportPdfService(new LayoutPdfRenderer());
        ReflectionTestUtils.setField(pdfService, "reportDir", tempDir.toString() + "/");

        List<ReportSchemeRow> noSupply = List.of(
                ReportSchemeRow.builder().schemeId(1).schemeName("Rampur WSS").imisId("RPWSS-108")
                        .jalMitraNames("Ramesh Kumar").jalMitraMobiles("919000000001").build());

        LocalDate reportDate = LocalDate.of(2026, 7, 19);
        Path localPdf = pdfService.generate(dailyKpis(), 21343L, "Binod Nimoli", "SECTION_OFFICER",
                builtIn(ReportKind.DAILY, "SECTION_OFFICER", "919999999999"), noSupply, List.of());
        String filename = localPdf.getFileName().toString();
        assertThat(localPdf.toFile()).exists();

        String objectKey = ReportFileNaming.dailyObjectKey("SECTION_OFFICER", filename, reportDate);
        String url = publisher.publish(localPdf, ReportFileNaming.DAILY_BUCKET, objectKey, ReportDeliveryMode.LINK);

        assertThat(objectKey).isEqualTo("SO/2026-07-19/" + filename);
        String storedKey = recordKey(url, ReportFileNaming.DAILY_BUCKET);
        assertThat(storedKey).matches("SO/2026-07-19/" + UUID_SEGMENT + "/" + Pattern.quote(filename));
        // The slashes must stay slashes: percent-encoding the whole key would store one object literally
        // named "SO%2F2026-07-19%2F…", and the URL would then address something that is not there.
        assertThat(url).doesNotContain("%2F");
        assertStoredAt(ReportFileNaming.DAILY_BUCKET, storedKey);
    }

    @Test
    void generatesTheSdoWeeklyReportAndUploadsItUnderItsWeekFolder() throws Exception {
        WeeklyReportPdfService pdfService = new WeeklyReportPdfService(new LayoutPdfRenderer());
        ReflectionTestUtils.setField(pdfService, "reportDir", tempDir.toString() + "/");

        LocalDate weekStart = LocalDate.of(2026, 7, 13);
        LocalDate weekEnd = LocalDate.of(2026, 7, 19);
        Path localPdf = pdfService.generate(weeklyKpis(), 5521L, "Bharat Sharma", "SUB_DIVISIONAL_OFFICER",
                builtIn(ReportKind.WEEKLY, "SUB_DIVISIONAL_OFFICER", ""), List.of(), List.of(), List.of(), List.of());
        String filename = localPdf.getFileName().toString();
        assertThat(localPdf.toFile()).exists();

        String objectKey = ReportFileNaming.weeklyObjectKey("SUB_DIVISIONAL_OFFICER", filename, weekStart, weekEnd);
        String url = publisher.publish(localPdf, ReportFileNaming.WEEKLY_BUCKET, objectKey, ReportDeliveryMode.LINK);

        assertThat(objectKey).isEqualTo("SDO/2026-07-13_to_2026-07-19/" + filename);
        String storedKey = recordKey(url, ReportFileNaming.WEEKLY_BUCKET);
        assertThat(storedKey).matches("SDO/2026-07-13_to_2026-07-19/" + UUID_SEGMENT + "/" + Pattern.quote(filename));
        assertStoredAt(ReportFileNaming.WEEKLY_BUCKET, storedKey);
    }

    @Test
    void createsTheBucketWhenItDoesNotExistYet() {
        // A fresh environment has neither water bucket, and a first run that failed on a missing one
        // would lose that day's reports for every officer. Uses its own bucket name so the assertion
        // holds regardless of what the other tests in this class have already created.
        String freshBucket = "probe-water-reports";
        HeadBucketRequest head = HeadBucketRequest.builder().bucket(freshBucket).build();
        assertThatThrownBy(() -> s3Client.headBucket(head)).isInstanceOf(NoSuchBucketException.class);

        storage.ensureBucket(freshBucket);

        assertThatCode(() -> s3Client.headBucket(head)).doesNotThrowAnyException();
        // Every report upload asks again, so a bucket that already exists must be left alone.
        assertThatCode(() -> storage.ensureBucket(freshBucket)).doesNotThrowAnyException();
    }

    @Test
    void stagesADocumentInTheDeliveryBucket_andHandsOutThatCopysUrl() throws Exception {
        DailyReportPdfService pdfService = new DailyReportPdfService(new LayoutPdfRenderer());
        ReflectionTestUtils.setField(pdfService, "reportDir", tempDir.toString() + "/");

        LocalDate reportDate = LocalDate.of(2026, 7, 19);
        Path localPdf = pdfService.generate(dailyKpis(), 21343L, "Binod Nimoli", "SECTION_OFFICER",
                builtIn(ReportKind.DAILY, "SECTION_OFFICER", ""), List.of(), List.of());
        String filename = localPdf.getFileName().toString();
        String objectKey = ReportFileNaming.dailyObjectKey("SECTION_OFFICER", filename, reportDate);
        storage.ensureBucket(ReportFileNaming.DAILY_BUCKET);
        Set<String> before = recordKeys(ReportFileNaming.DAILY_BUCKET);

        String url = publisher.publish(localPdf, ReportFileNaming.DAILY_BUCKET, objectKey, ReportDeliveryMode.DOCUMENT);

        // The store of record keeps its own copy: the SDC copy is the record.
        Set<String> added = recordKeys(ReportFileNaming.DAILY_BUCKET);
        added.removeAll(before);
        assertThat(added).singleElement().asString()
                .matches("SO/2026-07-19/" + UUID_SEGMENT + "/" + Pattern.quote(filename));
        assertStoredAt(ReportFileNaming.DAILY_BUCKET, added.iterator().next());
        String deliveryPrefix = endpoint() + "/" + DELIVERY_BUCKET + "/";
        assertThat(url).startsWith(deliveryPrefix);
        String deliveryKey = url.substring(deliveryPrefix.length());
        assertThat(deliveryKey).matches(ReportFileNaming.DAILY_BUCKET + "/" + UUID_SEGMENT + "/" + Pattern.quote(filename));
        assertStoredAt(DELIVERY_BUCKET, deliveryKey);
    }

    private Set<String> recordKeys(String bucket) {
        return s3Client.listObjectsV2Paginator(request -> request.bucket(bucket)).contents().stream()
                .map(S3Object::key)
                .collect(Collectors.toCollection(HashSet::new));
    }

    /** The object key a store-of-record URL addresses. */
    private static String recordKey(String url, String bucket) {
        String prefix = endpoint() + "/" + bucket + "/";
        assertThat(url).startsWith(prefix);
        return url.substring(prefix.length());
    }

    /** Fetches the object back, so the assertion is about what the store holds rather than what we sent. */
    private void assertStoredAt(String bucket, String objectKey) {
        ResponseBytes<GetObjectResponse> stored =
                s3Client.getObjectAsBytes(request -> request.bucket(bucket).key(objectKey));
        assertThat(stored.response().contentType()).isEqualTo("application/pdf");
        assertThat(new String(stored.asByteArray(), 0, 4, StandardCharsets.US_ASCII)).isEqualTo("%PDF");
    }

    private DailyReportKpis dailyKpis() {
        return DailyReportKpis.builder()
                .reportDate("2026-07-19")
                .cutoffIst("2026-07-19T16:00:00")
                .totalSchemes(148)
                .schemesSupplying(142)
                .schemesNotSupplying(6)
                .householdsWithSupply(14200)
                .householdsWithSupplyPct(95.9)
                .householdsWithoutSupply(600)
                .householdsWithoutSupplyPct(4.1)
                .totalHouseholds(14800)
                .avgLpcd(63)
                .anomalousCount(11)
                .noSupplySchemeIds(List.of(1))
                .schemeAnomalies(List.of())
                .build();
    }

    private WeeklyReportKpis weeklyKpis() {
        return WeeklyReportKpis.builder()
                .weekStart("2026-07-13")
                .weekEnd("2026-07-19")
                .previousWeekStart("2026-07-06")
                .previousWeekEnd("2026-07-12")
                .week(WeeklyReportKpis.WeekKpis.builder()
                        .totalSchemes(148).schemesSupplying(142).schemesNotSupplying(6)
                        .schemesLowLpcd(4).avgLpcd(63).build())
                .previousWeek(WeeklyReportKpis.WeekKpis.builder()
                        .totalSchemes(148).schemesSupplying(140).schemesNotSupplying(8)
                        .schemesLowLpcd(7).avgLpcd(61).build())
                .noSupplySchemeIds(List.of())
                .lowSupplyDaysSchemeIds(List.of())
                .lowLpcdSchemeIds(List.of())
                .sectionOfficerSummaries(List.of())
                .build();
    }
}
