package com.avalon.game.realtime;

import com.avalon.game.game.TeamDraft;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class RoomEventPublisher {
    private final ApplicationEventPublisher publisher;
    public RoomEventPublisher(ApplicationEventPublisher publisher) { this.publisher = publisher; }
    public void publish(long roomId, String type) {
        publish(new RoomEvent(roomId, type));
    }
    public void publishTeamDraft(long roomId, TeamDraft draft) {
        publish(new RoomEvent(roomId, "TEAM_DRAFT_UPDATED", draft, null, null));
    }
    public void publishOpeningCancelled(long roomId, long replacementId) {
        publishReplacement(roomId, replacementId, "OPENING_CANCELLED");
    }
    public void publishReplacement(long roomId, long replacementId, String type) {
        publish(new RoomEvent(roomId, type, null, replacementId, null));
    }
    public void publishMemberLeft(long roomId, long userId) {
        publish(new RoomEvent(roomId, "PLAYER_LEFT", null, null, userId));
    }
    public void publishMemberRemoved(long roomId, long userId) {
        publish(new RoomEvent(roomId, "MEMBER_REMOVED", null, null, userId));
    }
    private void publish(RoomEvent event) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { publisher.publishEvent(event); }
            });
        } else publisher.publishEvent(event);
    }
    public record RoomEvent(long roomId, String type, TeamDraft teamDraft, Long replacementRoomId, Long memberLeftUserId) {
        public RoomEvent(long roomId, String type) { this(roomId, type, null, null, null); }
    }
}
