package io.agentweave.chat;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@Profile("api")
@RequestMapping("/api/v1/sessions")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    @PostMapping
    public ResponseEntity<ChatService.CreateSessionResp> createSession(
            @RequestHeader(value = "X-User-Id", defaultValue = "1") long ownerId,
            @RequestHeader("Idempotency-Key") String idemKey,
            @RequestBody ChatService.CreateSessionReq req
    ) {
        var resp = chatService.createSession(ownerId, idemKey, req);
        return ResponseEntity.status(HttpStatus.CREATED).body(resp);
    }

    @PostMapping("/{id}/messages")
    public ResponseEntity<ChatService.SendMessageResp> sendMessage(
            @RequestHeader(value = "X-User-Id", defaultValue = "1") long ownerId,
            @RequestHeader("Idempotency-Key") String idemKey,
            @PathVariable("id") long sessionId,
            @RequestBody ChatService.SendMessageReq req
    ) {
        var resp = chatService.sendMessage(ownerId, sessionId, idemKey, req);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(resp);
    }

    @GetMapping("/{id}/messages")
    public List<ChatService.MessageView> listMessages(
            @RequestHeader(value = "X-User-Id", defaultValue = "1") long ownerId,
            @PathVariable("id") long sessionId,
            @RequestParam(value = "afterSeq", defaultValue = "0") long afterSeq,
            @RequestParam(value = "limit", defaultValue = "50") int limit
    ) {
        return chatService.listMessages(ownerId, sessionId, afterSeq, limit);
    }

    @GetMapping
    public List<ChatService.SessionSummary> listSessions(
            @RequestHeader(value = "X-User-Id", defaultValue = "1") long ownerId
    ) {
        return chatService.listSessions(ownerId);
    }
}