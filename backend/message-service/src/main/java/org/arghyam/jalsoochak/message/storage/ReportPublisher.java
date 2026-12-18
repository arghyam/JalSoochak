package org.arghyam.jalsoochak.message.storage;

import lombok.extern.slf4j.Slf4j;
import org.arghyam.jalsoochak.message.channel.provider.ReportDeliveryMode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;

/**
 * Stores a rendered report PDF and returns the URL handed to the WhatsApp provider.
 *
 * <p>Every report goes to the store of record. When an external delivery store is configured, a
 * report sent as a WhatsApp document is also copied there, because Meta downloads a document
 * itself and some deployments' store of record is out of its reach. See
 * {@code StorageProperties.Delivery}.
 *
 * <p>Both stores are read without credentials and the PDFs carry names and phone numbers, while the
 * caller's key is built from an officer id or name and a date. So every upload, in either store, sits
 * under a random UUID folder: that segment, not the key, is what keeps a report from being found.
 */
@Slf4j
public class ReportPublisher implements AutoCloseable {

    private static final String PDF_CONTENT_TYPE = "application/pdf";

    private final ObjectStorageService recordStore;
    private final ObjectStorageService deliveryStore;
    private final String deliveryBucket;
    private final AutoCloseable deliveryClient;

    /** Publishes to the store of record only. */
    public ReportPublisher(ObjectStorageService recordStore) {
        this.recordStore = Objects.requireNonNull(recordStore, "recordStore");
        this.deliveryStore = null;
        this.deliveryBucket = null;
        this.deliveryClient = null;
    }

    /**
     * Also stages document sends in {@code deliveryStore}, under {@code deliveryBucket}.
     *
     * @param deliveryClient the client behind {@code deliveryStore}. This publisher owns it and closes
     *                       it on {@link #close()}, since nothing else holds it
     */
    public ReportPublisher(ObjectStorageService recordStore, ObjectStorageService deliveryStore,
                           String deliveryBucket, AutoCloseable deliveryClient) {
        this.recordStore = Objects.requireNonNull(recordStore, "recordStore");
        this.deliveryStore = Objects.requireNonNull(deliveryStore, "deliveryStore");
        this.deliveryBucket = Objects.requireNonNull(deliveryBucket, "deliveryBucket");
        this.deliveryClient = Objects.requireNonNull(deliveryClient, "deliveryClient");
    }

    /**
     * Uploads {@code pdf} to the store of record in {@code bucket}, under {@code objectKey} with a
     * random folder before its filename ({@code SO/2026-07-19/<uuid>/daily_….pdf}), creating the bucket
     * first if it is missing, and returns the URL to send. A retry stores a new object.
     *
     * <p>For a {@link ReportDeliveryMode#DOCUMENT} send with a delivery store configured, the PDF is
     * copied there too and the copy's URL is returned. Otherwise the store-of-record URL is returned:
     * a link template's button prefix is frozen to it at approval, and a {@code null} mode means no
     * send will fetch the report, so no copy leaves the store of record.
     *
     * <p>Both uploads finish before this returns, so a failure in either store stops the send.
     *
     * @throws IOException when the PDF cannot be read
     * @throws org.arghyam.jalsoochak.message.exception.StorageException when either store refuses
     *         the bucket check or the upload
     */
    public String publish(Path pdf, String bucket, String objectKey, ReportDeliveryMode mode) throws IOException {
        String recordKey = recordKey(objectKey);
        recordStore.ensureBucket(bucket);
        upload(recordStore, pdf, bucket, recordKey);
        if (mode != ReportDeliveryMode.DOCUMENT || deliveryStore == null) {
            return recordStore.publicUrl(bucket, recordKey).toString();
        }
        String deliveryKey = deliveryKey(bucket, objectKey);
        upload(deliveryStore, pdf, deliveryBucket, deliveryKey);
        log.debug("[Storage] Staged {}/{} for document delivery as {}/{}", bucket, recordKey, deliveryBucket, deliveryKey);
        return deliveryStore.publicUrl(deliveryBucket, deliveryKey).toString();
    }

    @Override
    public void close() throws Exception {
        if (deliveryClient != null) {
            deliveryClient.close();
        }
    }

    /**
     * {@code <objectKey's folder>/<random UUID>/<filename>}, e.g.
     * {@code SO/2026-07-19/0b9d…/daily_water_report_SECTION_OFFICER_21343_2026-07-19.pdf}. The caller's
     * folders are kept so the store can still be browsed by role and date.
     */
    private static String recordKey(String objectKey) {
        int slash = objectKey.lastIndexOf('/');
        return objectKey.substring(0, slash + 1) + UUID.randomUUID() + "/" + objectKey.substring(slash + 1);
    }

    /**
     * {@code <bucket>/<random UUID>/<filename>}, e.g.
     * {@code daily-water-reports/0b9d…/daily_water_report_SECTION_OFFICER_21343_2026-07-19.pdf}. The
     * bucket prefix shows which record copy it came from.
     */
    private static String deliveryKey(String bucket, String objectKey) {
        String filename = objectKey.substring(objectKey.lastIndexOf('/') + 1);
        return bucket + "/" + UUID.randomUUID() + "/" + filename;
    }

    private static void upload(ObjectStorageService store, Path pdf, String bucket, String objectKey)
            throws IOException {
        try (InputStream content = Files.newInputStream(pdf)) {
            store.upload(bucket, objectKey, content, Files.size(pdf), PDF_CONTENT_TYPE);
        }
    }
}
