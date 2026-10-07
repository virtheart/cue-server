package com.virtheart.palink.core.model;

import cn.hutool.core.util.StrUtil;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Date;

import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.inc;
import static com.mongodb.client.model.Updates.set;

/**
 * 往会话里写一条消息：取号、插入、更新列表摘要，三步只在这里做一份。
 *
 * <p>用户发的和 Agent 回的走同一条路——"谁发的"只是参数。之前只有用户能写，
 * 等接 Agent 回复时再复制一遍取号逻辑，就会出现两套顺序口径。
 *
 * <p>库名从 {@code spring.mongodb.uri} 的路径段推导（.../cue），不在配置里落第二份。
 */
@Component
@RequiredArgsConstructor
public class MessageWriter {

    public static final String CONVERSATIONS = "cue_conversation";

    public static final String MESSAGES = "cue_message";

    public static final String READ_STATES = "cue_read_state";

    /** 摘要列只存这么长：列表页一次拉几十行，全文进摘要会把行宽撑爆。 */
    private static final int DIGEST_MAX = 60;

    private final MongoClient mongoClient;

    @Value("${spring.mongodb.uri}")
    private String mongoUri;

    private String databaseName;

    @PostConstruct
    void resolveDatabaseName() {
        databaseName = new ConnectionString(mongoUri).getDatabase();
        if (StrUtil.isBlank(databaseName)) {
            throw new IllegalStateException("spring.mongodb.uri 里没有库名，消息无处可存");
        }
    }

    public MongoDatabase database() {
        return mongoClient.getDatabase(databaseName);
    }

    public MongoCollection<Document> conversations() {
        return database().getCollection(CONVERSATIONS);
    }

    public MongoCollection<Document> messages() {
        return database().getCollection(MESSAGES);
    }

    /**
     * 追加一条消息并返回落库后的文档。
     *
     * <p>取号与摘要更新合成一次原子 $inc：少了这条，列表页就得为了显示"最近一条"回头扫消息表。
     *
     * @param senderType USER / AGENT / SYSTEM
     * @param senderId   按 senderType 分别指向 cue_user.id 或 cue_agent.id；SYSTEM 传 null
     * @param type       TEXT / IMAGE / FILE / ORDER
     * @param status     FINAL 定稿；STREAMING 表示还在往里写
     * @return 落库后的文档，含分配到的 seq
     */
    public Document append(String conversationId, String senderType, Long senderId, String type, String content,
                           String status) {
        ObjectId cid = new ObjectId(conversationId);
        // 存瞬时而不是 LocalDateTime：驱动把 LocalDateTime 按 UTC 编码，本地几点就当成几点存，
        // 读回来再套一次时区，界面上会整整差掉一个时区差（+08 时 04:46 发出去显示成 12:46）。
        Date now = new Date();
        Document conversation = conversations().findOneAndUpdate(eq("_id", cid),
            combine(inc("nextSeq", 1L),
                set("lastMessageAt", now),
                set("lastType", type),
                set("lastDigest", digest(content)),
                set("updateTime", now)),
            new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (conversation == null) {
            throw new IllegalStateException("会话不存在：" + conversationId);
        }
        long seq = conversation.getLong("nextSeq") - 1;
        Document doc = new Document("_id", new ObjectId())
            .append("conversationId", cid)
            .append("seq", seq)
            .append("senderType", senderType)
            .append("senderId", senderId)
            .append("type", type)
            .append("content", content)
            .append("status", status)
            .append("createTime", now)
            .append("updateTime", now);
        messages().insertOne(doc);
        return doc;
    }

    /**
     * 摘要：换行压成空格再截断，否则列表行会被一条长消息撑高。
     */
    private static String digest(String content) {
        return StrUtil.maxLength(StrUtil.nullToEmpty(content).replace("\n", " "), DIGEST_MAX);
    }
}
