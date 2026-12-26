package ids.cloud;

import ids.model.IdsModel;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchRequest;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchResponse;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Adapts files published by LocalReceiver to the same batches the worker receives from SQS. */
public final class LocalBatchWorker {
    private final Acknowledgements queue = new Acknowledgements();
    private final Worker worker;

    public LocalBatchWorker(DynamoDbClient db, String table, IdsModel model, String version) {
        worker = new Worker(queue, db, model, "local", table, version, "local-worker");
    }

    public int process(List<Path> files) throws IOException {
        var messages = new ArrayList<Message>();
        for (Path file : files) {
            String id = file.getFileName().toString();
            String queuedAt = Long.toString(Files.getLastModifiedTime(file).toMillis());
            messages.add(Message.builder().messageId(id).receiptHandle(id).body(Files.readString(file))
                    .attributes(Map.of(MessageSystemAttributeName.SENT_TIMESTAMP, queuedAt)).build());
        }
        queue.receipts.clear();
        worker.processBatch(messages);
        for (Message message : messages) {
            if (!queue.receipts.contains(message.receiptHandle())) {
                throw new IOException("Worker did not acknowledge " + message.messageId());
            }
        }
        for (Path file : files) Files.delete(file);
        return messages.size();
    }

    private static final class Acknowledgements implements SqsClient {
        private final Set<String> receipts = new HashSet<>();

        @Override
        public DeleteMessageBatchResponse deleteMessageBatch(DeleteMessageBatchRequest request) {
            request.entries().forEach(entry -> receipts.add(entry.receiptHandle()));
            return DeleteMessageBatchResponse.builder().build();
        }

        @Override public String serviceName() { return "sqs"; }
        @Override public void close() {}
    }
}
