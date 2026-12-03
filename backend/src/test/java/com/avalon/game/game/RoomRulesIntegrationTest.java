package com.avalon.game.game;

import com.avalon.game.auth.AuthInterceptor;
import com.avalon.game.auth.JwtService;
import com.avalon.game.common.BusinessException;
import com.avalon.game.common.GlobalExceptionHandler;
import com.avalon.game.game.AvalonRepository.GamePlayerRow;
import com.avalon.game.game.GameTypes.MissionChoice;
import com.avalon.game.game.GameTypes.Role;
import com.avalon.game.realtime.AvalonWebSocketHandler;
import com.avalon.game.realtime.RoomEventPublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.avalon.game.game.GameTypes.VoteChoice;
import com.avalon.game.room.RoomController;
import com.avalon.game.room.RoomService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.http.HttpHeaders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RoomRulesIntegrationTest {
    AnnotationConfigApplicationContext context;
    AvalonRepository repo;
    RoomService rooms;
    GameService games, otherClient;
    GameHistoryService history;
    long host, id;
    List<GamePlayerRow> players;

    @BeforeEach void setup() throws Exception {
        context = new AnnotationConfigApplicationContext(TeamDraftIntegrationTest.Config.class);
        TeamDraftIntegrationTest.initializeSchema(context.getBean(DataSource.class));
        repo = context.getBean(AvalonRepository.class);
        rooms = context.getBean(RoomService.class);
        games = context.getBean("games", GameService.class);
        otherClient = context.getBean("second", GameService.class);
        history = new GameHistoryService(repo);
        host = repo.insertUser("WECHAT", "host", "房主");
    }

    @AfterEach void close() {
        context.getBean(JdbcTemplate.class).execute("shutdown");
        context.close();
    }

    void start(int count, RoomRules rules) {
        var room = rooms.create(host, count, null, rules);
        id = room.roomId();
        for (int seat = 2; seat <= count; seat++) {
            long member = repo.insertUser("WECHAT", "member" + seat, "玩家" + seat);
            var joined = rooms.join(member, room.roomCode(), null);
            assertNull(joined.mySeatNo());
            rooms.seat(member, id, seat);
            assertEquals(rules, new RoomRules(joined.voteMode(), joined.maxRejections(), joined.leaderMode()));
        }
        games.start(host, id);
        players = repo.players(id);
        for (var p : players) games.confirmRole(p.userId(), id);
    }

    GameService.GameState state() { return otherClient.state(host, id); }
    GamePlayerRow member(long playerId) { return players.stream().filter(p -> p.id() == playerId).findFirst().orElseThrow(); }
    void propose() {
        var s = state();
        games.submitTeam(member(s.leaderPlayerId()).userId(), id,
                players.stream().limit(s.requiredTeamSize()).map(GamePlayerRow::id).toList());
    }
    void vote(boolean pass) {
        for (var p : players) games.vote(p.userId(), id, pass ? VoteChoice.APPROVE : VoteChoice.REJECT);
    }
    void completeMission() {
        for (long player : state().selectedPlayerIds()) games.mission(member(player).userId(), id, MissionChoice.SUCCESS);
    }

    private GameService.GameState playMission(boolean fails) {
        var game = state();
        int failureVotes = fails ? GameRuleConfig.forPlayers(game.playerCount()).failThreshold(game.missionNo()) : 0;
        var failing = players.stream().filter(p -> p.alignment() == GameTypes.Alignment.EVIL)
                .limit(failureVotes).map(GamePlayerRow::id).toList();
        var team = java.util.stream.Stream.concat(failing.stream(), players.stream().map(GamePlayerRow::id)
                        .filter(playerId -> !failing.contains(playerId)))
                .limit(game.requiredTeamSize()).toList();
        games.submitTeam(member(game.leaderPlayerId()).userId(), id, team);
        vote(true);
        GameService.GameState result = null;
        for (long playerId : team)
            result = games.mission(member(playerId).userId(), id,
                    failing.contains(playerId) ? MissionChoice.FAIL : MissionChoice.SUCCESS);
        return result;
    }

    @ParameterizedTest @ValueSource(strings = {"SSS", "SFSS", "SSFFS", "FFF"})
    void tenPlayerTerminalMissionSkipsLadyAndKeepsExistingInspections(String outcomes) {
        start(10, RoomRules.DEFAULT);
        for (int i = 0; i < outcomes.length(); i++) {
            var result = playMission(outcomes.charAt(i) == 'F');
            if (i == outcomes.length() - 1) {
                boolean evilWins = outcomes.charAt(i) == 'F';
                assertEquals(evilWins ? "FINISHED" : "ASSASSINATION", result.phase());
                assertEquals(evilWins ? 3 : outcomes.length() - 3, result.evilScore());
                assertEquals(evilWins ? 0 : 3, result.goodScore());
                assertEquals(i + 1, result.latestMissionResult().missionNo());
                int priorInspections = Math.max(0, Math.min(3, outcomes.length() - 2));
                long holder = result.ladyHolderPlayerId();
                assertEquals("INVALID_PHASE", assertThrows(BusinessException.class, () ->
                        otherClient.inspectWithLady(member(holder).userId(), id, players.getFirst().id())).getCode());
                assertEquals(priorInspections, history.timeline(host, id).ladyActions().size());
            } else if (i > 0) {
                assertEquals("LADY_OF_LAKE", result.phase());
                var holder = member(result.ladyHolderPlayerId());
                var target = games.state(holder.userId(), id).ladyEligibleTargetIds().getFirst();
                games.inspectWithLady(holder.userId(), id, target);
                assertEquals(i, history.timeline(host, id).ladyActions().size());
            }
        }
    }

    @Test void liveLadyHttpShowsTheSamePathAndOnlyTheAuthenticatedHoldersInspection() throws Exception {
        start(10, new RoomRules("DARK", 3, "SEQUENTIAL"));
        var two = players.get(1);
        var nine = players.get(8);
        var seven = players.get(6);
        repo.updateLadyHolder(id, two.id());
        repo.assignRole(id, nine.id(), Role.MORGANA);
        repo.assignRole(id, seven.id(), Role.LOYAL_SERVANT);
        players = repo.gamePlayers(id);
        var jwt = mock(JwtService.class);
        var json = new ObjectMapper();
        var socket = new AvalonWebSocketHandler(jwt, repo, json);
        observeRoomEvents(socket);
        var holderSocket = connect(socket, jwt, two.userId());
        var targetSocket = connect(socket, jwt, nine.userId());
        for (int mission = 1; mission <= 3; mission++) {
            playMission(mission == 1);
            if (mission == 2) {
                clearInvocations(holderSocket, targetSocket);
                games.inspectWithLady(two.userId(), id, nine.id());
                assertPublicEvents(json, holderSocket, "ROUND_CHANGED", "LADY_OF_LAKE_COMPLETED");
                assertPublicEvents(json, targetSocket, "ROUND_CHANGED", "LADY_OF_LAKE_COMPLETED");
            }
            if (mission == 3) games.inspectWithLady(nine.userId(), id, seven.id());
        }

        var outsider = repo.insertUser("WECHAT", "outside", "旁观者");
        for (var p : players) when(jwt.parse("seat" + p.seatNo())).thenReturn(p.userId());
        when(jwt.parse("outside")).thenReturn(outsider);
        var mvc = MockMvcBuilders.standaloneSetup(new GameHistoryController(history))
                .setControllerAdvice(new GlobalExceptionHandler()).addInterceptors(new AuthInterceptor(jwt)).build();
        var url = "/api/avalon/game/" + id + "/timeline";
        for (var p : players) {
            var reply = mvc.perform(get(url).header("Authorization", "Bearer seat" + p.seatNo())
                            .param("playerId", Long.toString(two.id())))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            var body = json.readTree(reply).get("data");
            var path = body.get("ladyActions");
            assertEquals(2, path.size());
            assertEquals(List.of(2, 9, 7), List.of(path.get(0).get("holderSeatNo").asInt(),
                    path.get(0).get("targetSeatNo").asInt(), path.get(1).get("targetSeatNo").asInt()));
            assertEquals(2, path.get(0).get("missionNo").asInt());
            assertEquals(3, path.get(1).get("missionNo").asInt());
            for (var event : path)
                assertEquals(Set.of("sequenceNo", "missionNo", "holderPlayerId", "holderSeatNo", "targetPlayerId", "targetSeatNo"),
                        json.convertValue(event, Map.class).keySet());
            var inspections = body.get("myLadyInspections");
            if (p.id() == two.id() || p.id() == nine.id()) {
                assertEquals(1, inspections.size());
                assertEquals(p.id(), inspections.get(0).get("holderPlayerId").asLong());
                assertEquals(p.id() == two.id() ? "EVIL" : "GOOD", inspections.get(0).get("resultAlignment").asText());
            } else assertTrue(inspections.isEmpty(), reply);
        }
        mvc.perform(get(url).header("Authorization", "Bearer outside")).andExpect(status().isForbidden());
        repo.finish(id, GameTypes.Winner.EVIL, "MERLIN_ASSASSINATED", null);
        assertEquals(2, history.replay(host, id).ladyActions().size());
    }

    @Test void progressBroadcastsAfterCommitToBothClientsWithoutActionDetails() throws Exception {
        start(5, new RoomRules("DARK", 3, "SEQUENTIAL"));
        var jwt = mock(JwtService.class);
        var json = new ObjectMapper();
        var socket = new AvalonWebSocketHandler(jwt, repo, json);
        observeRoomEvents(socket);
        var first = connect(socket, jwt, players.getFirst().userId());
        var second = connect(socket, jwt, players.getLast().userId());
        propose();
        clearInvocations(first, second);

        var transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        transaction.executeWithoutResult(status -> {
            games.vote(host, id, VoteChoice.APPROVE);
            assertTrue(mockingDetails(first).getInvocations().isEmpty());
            assertTrue(mockingDetails(second).getInvocations().isEmpty());
            status.setRollbackOnly();
        });
        assertTrue(state().votedPlayerIds().isEmpty());
        verify(first, never()).sendMessage(any());

        games.vote(host, id, VoteChoice.APPROVE);
        assertPublicEvents(json, first, "VOTE_PROGRESS_UPDATED");
        assertPublicEvents(json, second, "VOTE_PROGRESS_UPDATED");
        var viewer = players.getLast().userId();
        assertEquals(List.of(players.getFirst().id()), otherClient.state(viewer, id).votedPlayerIds());
        for (var p : players.subList(1, players.size() - 1)) games.vote(p.userId(), id, VoteChoice.APPROVE);
        clearInvocations(first, second);
        games.vote(viewer, id, VoteChoice.APPROVE);
        assertPublicEvents(json, first, "TEAM_APPROVED", "MISSION_STARTED", "VOTE_COMPLETED");
        assertPublicEvents(json, second, "TEAM_APPROVED", "MISSION_STARTED", "VOTE_COMPLETED");

        clearInvocations(first, second);
        games.mission(host, id, MissionChoice.SUCCESS);
        assertPublicEvents(json, first, "MISSION_PROGRESS_UPDATED");
        assertPublicEvents(json, second, "MISSION_PROGRESS_UPDATED");
        assertEquals(List.of(players.getFirst().id()), otherClient.state(viewer, id).missionSubmittedPlayerIds());
        clearInvocations(first, second);
        games.mission(players.get(1).userId(), id, MissionChoice.SUCCESS);
        assertPublicEvents(json, first, "ROUND_CHANGED", "MISSION_COMPLETED");
        assertPublicEvents(json, second, "ROUND_CHANGED", "MISSION_COMPLETED");
    }

    private void observeRoomEvents(AvalonWebSocketHandler socket) {
        context.addApplicationListener(e -> {
            if (e instanceof PayloadApplicationEvent<?> p && p.getPayload() instanceof RoomEventPublisher.RoomEvent event)
                socket.onRoomEvent(event);
        });
    }

    private WebSocketSession connect(AvalonWebSocketHandler socket, JwtService jwt, long userId) throws Exception {
        var session = mock(WebSocketSession.class);
        var headers = new HttpHeaders();
        headers.set("Authorization", "Bearer user" + userId);
        when(session.getHandshakeHeaders()).thenReturn(headers);
        when(session.getId()).thenReturn("user" + userId);
        when(session.isOpen()).thenReturn(true);
        when(jwt.parse("user" + userId)).thenReturn(userId);
        socket.afterConnectionEstablished(session);
        return session;
    }

    private void assertPublicEvents(ObjectMapper json, WebSocketSession session, String... types) throws Exception {
        var messages = ArgumentCaptor.forClass(TextMessage.class);
        verify(session, times(types.length)).sendMessage(messages.capture());
        for (int i = 0; i < types.length; i++) {
            var body = json.readTree(messages.getAllValues().get(i).getPayload());
            assertEquals(types[i], body.get("type").asText());
            assertEquals(id, body.get("roomId").asLong());
            assertEquals(Set.of("type", "roomId", "at"), json.convertValue(body, Map.class).keySet());
        }
    }

    @Test void createAndJoinCannotGiveOneAccountTwoActiveRooms() throws Exception {
        long other = repo.insertUser("WECHAT", "join-owner", "房主乙");
        var target = rooms.create(other, 5, null);
        Object[] result = race(() -> rooms.create(host, 5, null), () -> rooms.join(host, target.roomCode(), null));
        assertEquals(1, Arrays.stream(result).filter(RoomService.RoomView.class::isInstance).count());
        assertEquals(1, Arrays.stream(result).filter("ACTIVE_ROOM_EXISTS"::equals).count());
        assertNotNull(rooms.current(host));
    }

    @Test void standingKeepsMembershipAndWaitingExitReleasesTheSeat() {
        var lobby = rooms.create(host, 5, null);
        long member = repo.insertUser("WECHAT", "standing", "站立者");
        rooms.join(member, lobby.roomCode(), null);
        rooms.seat(member, lobby.roomId(), 2);
        rooms.addBot(host, lobby.roomId());
        assertNull(rooms.stand(host, lobby.roomId()).mySeatNo());
        assertFalse(rooms.current(host).host());
        assertTrue(rooms.current(member).host());
        assertEquals("ACTIVE_ROOM_EXISTS", assertThrows(BusinessException.class, () -> rooms.create(host, 5, null)).getCode());
        assertEquals(1, rooms.seat(host, lobby.roomId(), 1).mySeatNo());
        assertEquals(2, rooms.get(member, lobby.roomId()).mySeatNo());
        rooms.leave(host, lobby.roomId());
        assertTrue(rooms.current(member).host());
        assertNull(rooms.current(host));
        assertEquals(2, rooms.current(member).mySeatNo());
        assertEquals("HOST_MUST_STAY", assertThrows(BusinessException.class, () -> rooms.leave(member, lobby.roomId())).getCode());
        games.end(member, lobby.roomId());
        assertTrue(repo.game(lobby.roomId(), false).isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {false,true})
    void leavingRoleConfirmReplacesLobbyAndKeepsSeatsRulesAndRealOwner(boolean ownerLeaves) throws Exception {
        var original = openConfirming();
        var leaving = players.get(ownerLeaves ? 0 : 2);
        games.confirmRole(players.get(1).userId(), id);
        var snapshot = otherClient.state(players.get(1).userId(), id);
        assertEquals(List.of(players.get(1).id()), snapshot.confirmedPlayerIds());
        var json = new ObjectMapper();
        var jwt = mock(JwtService.class);
        var socket = new AvalonWebSocketHandler(jwt, repo, json);
        observeRoomEvents(socket);
        var kept = connect(socket, jwt, players.get(1).userId());
        var departed = connect(socket, jwt, leaving.userId());
        clearInvocations(kept, departed);

        rooms.leave(leaving.userId(), id);
        var waiting = rooms.get(players.get(1).userId(), id); // Offline clients can reopen the old ID.
        assertNotEquals(id, waiting.roomId());
        assertEquals("WAITING", waiting.status());
        assertEquals(original.roomCode(), waiting.roomCode());
        assertEquals(5, waiting.maxPlayers());
        assertEquals("DARK", waiting.voteMode());
        assertEquals(3, waiting.maxRejections());
        assertEquals("RANDOM", waiting.leaderMode());
        assertEquals(List.of(1,2,3,4,5).stream().filter(seat -> !seat.equals(leaving.seatNo())).toList(),
                waiting.players().stream().map(RoomService.PlayerView::seatNo).toList());
        assertEquals(4, waiting.seatedPlayers());
        assertNull(rooms.current(leaving.userId()));
        assertTrue(repo.players(id).isEmpty());
        assertEquals("CLOSED", repo.game(id, false).orElseThrow().status());
        assertThrows(BusinessException.class, () -> history.replay(players.get(1).userId(), id));
        assertThrows(BusinessException.class, () -> history.timeline(players.get(1).userId(), id));
        assertThrows(BusinessException.class, () -> games.confirmRole(players.get(1).userId(), id));
        long owner = repo.game(waiting.roomId(), false).orElseThrow().ownerUserId();
        if (!ownerLeaves) assertEquals(host, owner);
        else assertTrue(players.stream().skip(1).anyMatch(p -> p.userId() == owner));
        var messages = ArgumentCaptor.forClass(TextMessage.class);
        verify(kept).sendMessage(messages.capture());
        var event = json.readTree(messages.getValue().getPayload());
        assertEquals("OPENING_CANCELLED", event.get("type").asText());
        assertEquals(id, event.get("previousRoomId").asLong());
        assertEquals(waiting.roomId(), event.get("roomId").asLong());
        assertPublicEvents(json, departed, "ROOM_CLOSED");

        rooms.join(leaving.userId(), original.roomCode(), null);
        rooms.seat(leaving.userId(), waiting.roomId(), leaving.seatNo());
        games.start(owner, waiting.roomId());
        assertEquals("ROLE_CONFIRM", games.state(owner, waiting.roomId()).phase());
        assertTrue(games.state(owner, waiting.roomId()).confirmedPlayerIds().isEmpty());
        assertTrue(repo.players(waiting.roomId()).stream().allMatch(p -> p.role() != null && !p.confirmed()));
        assertTrue(repo.players(waiting.roomId()).stream().noneMatch(p -> players.stream().anyMatch(old -> p.id() == old.id())));
    }

    @Test void lastConfirmationAndLeaveUseTheSameLockedGame() throws Exception {
        openConfirming();
        for (var player : players.subList(0, 4)) games.confirmRole(player.userId(), id);
        long last = players.getLast().userId();
        long leaving = players.getFirst().userId();
        var result = race(() -> games.confirmRole(last, id), () -> { rooms.leave(leaving, id); return "LEFT"; });
        if ("LEFT".equals(result[1])) {
            assertEquals("NOT_FOUND", result[0]);
            assertNull(rooms.current(leaving));
            assertEquals("WAITING", rooms.current(last).status());
            assertEquals("CLOSED", repo.game(id, false).orElseThrow().status());
        } else {
            assertEquals("INVALID_PHASE", result[1]);
            assertEquals("TEAM_BUILDING", state().phase());
            assertEquals(id, rooms.current(leaving).roomId());
        }
    }

    private RoomService.RoomView openConfirming() {
        var created = rooms.create(host, 5, null, new RoomRules("DARK", 3, "RANDOM"));
        id = created.roomId();
        for (int seat = 2; seat <= 5; seat++) {
            long user = repo.insertUser("WECHAT", "opening" + seat, "玩家" + seat);
            rooms.join(user, created.roomCode(), null);
            rooms.seat(user, id, seat);
        }
        games.start(host, id);
        players = repo.players(id);
        return created;
    }

    @Test void capacityAndStableInvitationsAreIdempotentUnderConcurrency() throws Exception {
        var room = rooms.create(host, 5, null);
        long root = room.roomRootId();
        assertEquals(1, rooms.join(host, room.roomCode(), root, true).mySeatNo());
        assertTrue(rooms.join(host, room.roomCode(), null, true).host());
        assertEquals("INVITE_EXPIRED", assertThrows(BusinessException.class,
                () -> rooms.join(newMember("unsafe"), room.roomCode(), null, true)).getCode());
        for (int i = 0; i < 18; i++) {
            long user = newMember("fill" + i);
            var joined = rooms.join(user, room.roomCode(), null);
            assertNull(joined.mySeatNo());
            assertEquals(RoomService.MemberMode.UNSEATED, joined.memberMode());
            if (i == 0) {
                rooms.seat(user, room.roomId(), 2);
                rooms.seat(user, room.roomId(), 5);
                assertEquals(5, rooms.join(user, room.roomCode(), root, true).mySeatNo());
            }
        }
        long one = newMember("last one"), two = newMember("last two");
        var results = race(() -> rooms.join(one, room.roomCode(), root, true), () -> rooms.join(two, room.roomCode(), null));
        assertEquals(1, Arrays.stream(results).filter("ROOM_FULL"::equals).count());
        var accepted = Arrays.stream(results).filter(RoomService.RoomView.class::isInstance)
                .map(RoomService.RoomView.class::cast).findFirst().orElseThrow();
        assertEquals(20, accepted.currentPlayers());
        assertEquals(2, accepted.seatedPlayers());
        long winner = rooms.current(one) != null ? one : two;
        assertEquals(accepted.myPlayerId(), rooms.join(winner, room.roomCode(), root, true).myPlayerId());
        rooms.leave(winner, room.roomId());
        long previouslyRejected = winner == one ? two : one;
        assertEquals(20, rooms.join(previouslyRejected, room.roomCode(), null).currentPlayers());
        games.end(host, room.roomId());
        // Simulate a historically reused six-digit code without preserving its original room generation.
        long unrelated = repo.insertWaitingGame(room.roomCode(), one, 5, RoomRules.DEFAULT);
        repo.insertGamePlayer(unrelated, one, "其他房主", 1);
        assertEquals("INVITE_EXPIRED", assertThrows(BusinessException.class,
                () -> rooms.join(newMember("unrelated"), room.roomCode(), root, true)).getCode());
    }

    @ParameterizedTest @ValueSource(strings = {"OPEN", "DARK"})
    void spectatorsReceiveOnlyPublicDataAndReturnToTheNextLobby(String mode) throws Exception {
        var room = rooms.create(host, 10, null, new RoomRules(mode, 3, "RANDOM"));
        id = room.roomId();
        for (int seat = 2; seat <= 10; seat++) {
            long member = newMember("player-" + seat);
            rooms.join(member, room.roomCode(), room.roomRootId(), true);
            rooms.seat(member, id, seat);
        }
        long viewer = newMember("viewer"), other = newMember("viewer-two");
        rooms.join(viewer, room.roomCode(), null);
        rooms.join(other, room.roomCode(), room.roomRootId(), true);
        assertTrue(rooms.get(host, id).canStart());
        assertEquals(12, rooms.get(host, id).currentPlayers());
        games.start(host, id);
        players = repo.gamePlayers(id);
        assertEquals(10, players.size());
        var view = rooms.current(viewer);
        assertEquals(RoomService.MemberMode.SPECTATOR, view.memberMode());
        assertEquals(10, view.participantCount());
        assertEquals(10, view.players().size());
        assertEquals("WAITING", view.forLegacyClient().status());
        assertNull(view.forLegacyClient().currentGameId());
        assertEquals("PLAYING", view.status());
        var jwt = mock(JwtService.class);
        var socket = new AvalonWebSocketHandler(jwt, repo, new ObjectMapper());
        observeRoomEvents(socket);
        when(jwt.parse("legacy-viewer")).thenReturn(viewer);
        var mvc = MockMvcBuilders.standaloneSetup(new RoomController(rooms)).setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(new AuthInterceptor(jwt)).build();
        mvc.perform(post("/api/avalon/room/join").header("Authorization", "Bearer legacy-viewer")
                        .contentType("application/json").content(new ObjectMapper().writeValueAsString(Map.of("roomCode", room.roomCode()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PLAYING"))
                .andExpect(jsonPath("$.data.memberMode").value("SPECTATOR"));
        mvc.perform(get("/api/avalon/room/" + id).header("Authorization", "Bearer legacy-viewer"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("WAITING"))
                .andExpect(jsonPath("$.data.currentGameId").doesNotExist());
        var watching = connect(socket, jwt, viewer);
        var leaving = connect(socket, jwt, other);
        rooms.leave(other, id);
        verify(leaving).close(org.springframework.web.socket.CloseStatus.NORMAL);
        assertEquals("ROLE_CONFIRM", games.state(viewer, id).phase());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> games.myRole(viewer, id)).getCode());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> games.confirmRole(viewer, id)).getCode());
        assertEquals("INVALID_PHASE", assertThrows(BusinessException.class, () -> rooms.seat(viewer, id, 1)).getCode());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> games.end(viewer, id)).getCode());
        for (var player : players.subList(0, 9)) games.confirmRole(player.userId(), id);
        assertEquals(9, games.state(viewer, id).confirmedPlayerIds().size());
        games.confirmRole(players.getLast().userId(), id);
        assertEquals("TEAM_BUILDING", games.state(viewer, id).phase());

        var leader = state();
        assertThrows(BusinessException.class, () -> games.updateTeamDraft(viewer, id,
                new GameService.TeamDraftRequest(List.of(players.getFirst().id()), 1, 1, leader.leaderPlayerId(), 0)));
        assertThrows(BusinessException.class, () -> games.submitTeam(member(leader.leaderPlayerId()).userId(), id,
                List.of(players.getFirst().id(), players.get(1).id(), view.myPlayerId())));
        games.updateTeamDraft(member(leader.leaderPlayerId()).userId(), id,
                new GameService.TeamDraftRequest(List.of(players.getFirst().id()), 1, 1, leader.leaderPlayerId(), 0));
        assertEquals(List.of(players.getFirst().id()), games.state(viewer, id).teamDraft().selectedPlayerIds());
        assertEquals(RoomService.MemberMode.SPECTATOR, rooms.join(other, room.roomCode(), room.roomRootId(), true).memberMode());
        propose();
        assertThrows(BusinessException.class, () -> games.vote(viewer, id, VoteChoice.APPROVE));
        for (var player : players.subList(0, 9)) games.vote(player.userId(), id, VoteChoice.APPROVE);
        assertEquals(9, games.state(viewer, id).votedPlayerIds().size());
        assertTrue(games.state(viewer, id).votes().isEmpty());
        assertTrue(history.timeline(viewer, id).proposals().getLast().votes().isEmpty());
        games.vote(players.getLast().userId(), id, VoteChoice.APPROVE);
        assertEquals(mode.equals("OPEN") ? 10 : 0, history.timeline(viewer, id).proposals().getLast().votes().size());
        assertThrows(BusinessException.class, () -> games.mission(viewer, id, MissionChoice.SUCCESS));
        completeMission();
        propose();
        vote(true);
        completeMission();

        var lady = games.state(viewer, id);
        assertEquals("LADY_OF_LAKE", lady.phase());
        assertTrue(lady.ladyEligibleTargetIds().isEmpty());
        var holder = member(lady.ladyHolderPlayerId());
        var holderState = games.state(holder.userId(), id);
        assertFalse(holderState.ladyEligibleTargetIds().contains(view.myPlayerId()));
        assertThrows(BusinessException.class, () -> games.inspectWithLady(viewer, id, holderState.ladyEligibleTargetIds().getFirst()));
        games.inspectWithLady(holder.userId(), id, holderState.ladyEligibleTargetIds().getFirst());
        assertEquals(1, history.timeline(viewer, id).ladyActions().size());
        assertTrue(history.timeline(viewer, id).myLadyInspections().isEmpty());
        assertEquals(1, history.timeline(holder.userId(), id).myLadyInspections().size());

        var assassin = players.stream().filter(player -> player.role() == Role.ASSASSIN).findFirst().orElseThrow();
        assertThrows(BusinessException.class, () -> games.startAssassination(viewer, id));
        games.startAssassination(assassin.userId(), id);
        var validTarget = players.stream().filter(p -> p.role() == Role.MERLIN).findFirst().orElseThrow();
        assertThrows(BusinessException.class, () -> games.selectAssassinationTarget(assassin.userId(), id, view.myPlayerId()));
        games.selectAssassinationTarget(assassin.userId(), id, validTarget.id());
        assertEquals(validTarget.id(), games.state(viewer, id).assassinationTarget().playerId());
        assertTrue(games.state(viewer, id).revealedEvilIdentities().stream().noneMatch(p -> p.playerId() == view.myPlayerId()));
        games.assassinate(assassin.userId(), id, validTarget.id());

        long late = newMember("late-settlement");
        assertEquals(RoomService.MemberMode.SPECTATOR, rooms.join(late, room.roomCode(), null).memberMode());
        assertEquals(10, games.state(late, id).identities().size());
        assertEquals(validTarget.nickname(), games.state(viewer, id).finalTargetName());
        assertThrows(BusinessException.class, () -> history.replay(viewer, id));
        assertThrows(BusinessException.class, () -> games.restart(viewer, id));
        assertEquals(10, history.replay(host, id).players().size());
        var me = new com.avalon.game.me.MeService(repo, context.getBean(JdbcTemplate.class));
        assertEquals(0, me.stats(viewer).totalGames());
        assertEquals(1, me.stats(host).totalGames());
        var next = games.restart(host, id);
        assertEquals(room.roomRootId(), next.roomRootId());
        assertEquals(13, next.currentPlayers());
        assertEquals(RoomService.MemberMode.UNSEATED, rooms.current(viewer).memberMode());
        assertEquals(next.roomId(), rooms.join(viewer, room.roomCode(), room.roomRootId(), true).roomId());
        assertTrue(org.mockito.Mockito.mockingDetails(watching).getInvocations().stream().anyMatch(invocation ->
                invocation.getMethod().getName().equals("sendMessage") && ((TextMessage) invocation.getArgument(0)).getPayload().contains("REMATCH_CREATED")));
    }

    @Test void cancellationKeepsSpectatorsAndOnlyTransferredHostCanStart() {
        var original = openConfirming();
        long viewer = newMember("waiting-observer");
        rooms.join(viewer, original.roomCode(), original.roomRootId(), true);
        rooms.leave(players.get(1).userId(), id);
        var waiting = rooms.current(viewer);
        assertEquals(RoomService.MemberMode.UNSEATED, waiting.memberMode());
        assertEquals(original.roomRootId(), waiting.roomRootId());
        rooms.stand(host, waiting.roomId());
        long p1 = newMember("seat-one"), p2 = newMember("seat-two");
        rooms.join(p1, original.roomCode(), original.roomRootId(), true);
        rooms.join(p2, original.roomCode(), original.roomRootId(), true);
        rooms.seat(p1, waiting.roomId(), 1);
        rooms.seat(p2, waiting.roomId(), 2);
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> games.start(host, waiting.roomId())).getCode());
        long owner = repo.game(waiting.roomId(), false).orElseThrow().ownerUserId();
        assertTrue(rooms.current(owner).host());
        games.start(owner, waiting.roomId());
        assertEquals(RoomService.MemberMode.SPECTATOR, rooms.current(host).memberMode());
        assertNotEquals(host, repo.game(waiting.roomId(), false).orElseThrow().ownerUserId());
    }

    @Test void hostCanRemoveOnlyOtherSeatedMembersAndRemovedSocketIsDetached() throws Exception {
        var room = rooms.create(host, 5, null);
        id = room.roomId();
        long guest = newMember("removed"), outsider = newMember("outside"), standing = newMember("standing");
        var joined = rooms.join(guest, room.roomCode(), null);
        rooms.seat(guest, id, 5);
        var unseated = rooms.join(standing, room.roomCode(), null);
        var otherRoom = rooms.create(outsider, 5, null);
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> rooms.removeMember(guest, id, room.myPlayerId())).getCode());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> rooms.removeMember(outsider, id, joined.myPlayerId())).getCode());
        for (long invalid : List.of(room.myPlayerId(), otherRoom.myPlayerId(), unseated.myPlayerId()))
            assertEquals("PARAM_ERROR", assertThrows(BusinessException.class, () -> rooms.removeMember(host, id, invalid)).getCode());

        var jwt = mock(JwtService.class);
        var json = new ObjectMapper();
        var socket = new AvalonWebSocketHandler(jwt, repo, json);
        observeRoomEvents(socket);
        var guestSocket = connect(socket, jwt, guest);
        var hostSocket = connect(socket, jwt, host);
        clearInvocations(guestSocket, hostSocket);
        when(jwt.parse("owner")).thenReturn(host);
        var mvc = MockMvcBuilders.standaloneSetup(new RoomController(rooms))
                .setControllerAdvice(new GlobalExceptionHandler()).addInterceptors(new AuthInterceptor(jwt)).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                    "/api/avalon/room/" + id + "/members/" + joined.myPlayerId()).header("Authorization", "Bearer owner"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.currentPlayers").value(2));
        assertNull(rooms.current(guest));
        assertFalse(repo.player(id, guest).isPresent());
        var event = ArgumentCaptor.forClass(TextMessage.class);
        verify(guestSocket).sendMessage(event.capture());
        assertEquals("MEMBER_REMOVED", json.readTree(event.getValue().getPayload()).get("type").asText());
        verify(guestSocket).close(org.springframework.web.socket.CloseStatus.NORMAL);
        clearInvocations(guestSocket);
        rooms.seat(standing, id, 5);
        verify(guestSocket, never()).sendMessage(any(TextMessage.class));
        assertNotEquals(joined.myPlayerId(), rooms.join(guest, room.roomCode(), null).myPlayerId());
    }

    @Test void memberRemovalAndStartingShareTheRoomLock() throws Exception {
        var room = rooms.create(host, 5, null);
        id = room.roomId();
        long target = 0;
        for (int seat = 2; seat <= 5; seat++) {
            long user = newMember("race" + seat);
            target = rooms.join(user, room.roomCode(), null).myPlayerId();
            rooms.seat(user, id, seat);
        }
        long playerId = target;
        var result = race(() -> games.start(host, id), () -> rooms.removeMember(host, id, playerId));
        if (result[0] instanceof GameService.GameState) {
            assertEquals("INVALID_PHASE", result[1]);
            assertTrue(repo.gamePlayer(id, playerId).isPresent());
        } else {
            assertEquals("SEATS_INCOMPLETE", result[0]);
            assertInstanceOf(RoomService.RoomView.class, result[1]);
            assertTrue(repo.gamePlayer(id, playerId).isEmpty());
        }
    }

    @Test void lastRealParticipantClosesSettlementAndKeepsReplayAndStats() throws Exception {
        start(5, new RoomRules("DARK", 3, "RANDOM"));
        long watcher = newMember("watch-close");
        var room = rooms.current(host);
        rooms.join(watcher, room.roomCode(), null);
        var merlin = players.stream().filter(p -> p.role() == Role.MERLIN).findFirst().orElseThrow();
        games.surrenderMerlin(merlin.userId(), id);
        assertEquals("FINISHED", state().phase());
        var jwt = mock(JwtService.class);
        var json = new ObjectMapper();
        var socket = new AvalonWebSocketHandler(jwt, repo, json);
        observeRoomEvents(socket);
        var watching = connect(socket, jwt, watcher);
        rooms.leave(host, id);
        long newOwner = repo.game(id, false).orElseThrow().ownerUserId();
        assertNotEquals(host, newOwner);
        assertNotEquals(watcher, newOwner);
        for (var player : players.subList(1, players.size())) rooms.leave(player.userId(), id);
        assertNull(rooms.current(watcher));
        assertEquals("CLOSED", repo.game(id, false).orElseThrow().status());
        assertEquals("INVITE_EXPIRED", assertThrows(BusinessException.class,
                () -> rooms.join(newMember("late-watch"), room.roomCode(), room.roomRootId(), true)).getCode());
        assertEquals(5, history.replay(host, id).players().size());
        var me = new com.avalon.game.me.MeService(repo, context.getBean(JdbcTemplate.class));
        assertEquals(1, me.stats(host).totalGames());
        assertEquals(0, me.stats(watcher).totalGames());
        var messages = ArgumentCaptor.forClass(TextMessage.class);
        verify(watching, atLeastOnce()).sendMessage(messages.capture());
        assertTrue(messages.getAllValues().stream().anyMatch(m -> m.getPayload().contains("ROOM_CLOSED")));
    }

    @Test void standingAndBotManagementUseCurrentRealOwner() {
        var room = rooms.create(host, 5, null);
        long guest = newMember("unseat-in-prod");
        rooms.join(guest, room.roomCode(), null);
        rooms.addBot(host, room.roomId());
        assertEquals("HOST_MUST_STAY", assertThrows(BusinessException.class, () -> rooms.stand(host, room.roomId())).getCode());
        rooms.seat(guest, room.roomId(), 3);

        var stood = rooms.stand(host, room.roomId());
        assertFalse(stood.host());
        assertTrue(stood.testFeatures());
        assertNull(stood.mySeatNo());
        assertEquals(3, stood.currentPlayers());
        assertTrue(rooms.current(guest).host());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> rooms.addBot(host, room.roomId())).getCode());
        var bot = stood.players().stream().filter(RoomService.PlayerView::isBot).findFirst().orElseThrow();
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> rooms.removeBot(host, room.roomId(), bot.playerId())).getCode());
        assertEquals(2, rooms.removeBot(guest, room.roomId(), bot.playerId()).currentPlayers());
        assertFalse(rooms.seat(host, room.roomId(), 1).host());
    }

    @Test void standingOwnerTransfersToFirstOtherRealSeatAndProductionRejectsBotApis() {
        var room = rooms.create(host, 5, null);
        assertFalse(room.canLeaveLobby());
        assertEquals("HOST_MUST_STAY", assertThrows(BusinessException.class, () -> rooms.stand(host, room.roomId())).getCode());
        long next = newMember("next"), entrant = newMember("entrant");
        rooms.join(next, room.roomCode(), null);
        rooms.leave(host, room.roomId());
        assertTrue(rooms.current(next).host());
        assertNull(rooms.current(next).mySeatNo());
        rooms.join(entrant, room.roomCode(), null);
        assertTrue(rooms.seat(entrant, room.roomId(), 3).host());
        assertFalse(rooms.current(next).host());

        var environment = new org.springframework.mock.env.MockEnvironment();
        environment.setActiveProfiles("local", "prod");
        var production = new RoomService(repo, context.getBean(RoomEventPublisher.class), environment);
        assertFalse(production.get(entrant, room.roomId()).testFeatures());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> production.addBot(entrant, room.roomId())).getCode());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> production.removeBot(entrant, room.roomId(), 1)).getCode());
    }

    @Test void productionBotGrantRequiresBothTheAllowedAccountAndTheDeveloperKey() throws Exception {
        var room = rooms.create(host, 5, null);
        long otherHost = newMember("other-host");
        var other = rooms.create(otherHost, 5, null);
        String key = "a".repeat(64);
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        String hash = HexFormat.of().formatHex(digest.digest(key.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        var environment = new org.springframework.mock.env.MockEnvironment()
                .withProperty("AVALON_DEVELOPER_BOTS_USER_ID", Long.toString(host))
                .withProperty("AVALON_DEVELOPER_BOTS_KEY_SHA256", hash);
        environment.setActiveProfiles("prod");
        var production = new RoomService(repo, context.getBean(RoomEventPublisher.class), environment);
        var jwt = mock(JwtService.class);
        when(jwt.parse("host")).thenReturn(host);
        when(jwt.parse("other")).thenReturn(otherHost);
        var mvc = MockMvcBuilders.standaloneSetup(new RoomController(production))
                .setControllerAdvice(new GlobalExceptionHandler()).addInterceptors(new AuthInterceptor(jwt)).build();
        String url = "/api/avalon/room/" + room.roomId();
        String header = "X-Avalon-Developer-Bot-Key";
        mvc.perform(get(url).header("Authorization", "Bearer host").header("X-Avalon-Room-UI", "3.7"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.testFeatures").value(false));
        mvc.perform(get(url).header("Authorization", "Bearer host").header("X-Avalon-Room-UI", "3.7").header(header, key))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.testFeatures").value(true));
        mvc.perform(post(url + "/bots").header("Authorization", "Bearer host"))
                .andExpect(status().isForbidden());
        mvc.perform(post(url + "/bots").header("Authorization", "Bearer host").header(header, "b".repeat(64)))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/avalon/room/" + other.roomId() + "/bots")
                        .header("Authorization", "Bearer other").header(header, key))
                .andExpect(status().isForbidden());
        mvc.perform(post(url + "/bots").header("Authorization", "Bearer host").header(header, key))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.seatedPlayers").value(2));
        var bot = production.get(host, room.roomId()).players().stream().filter(RoomService.PlayerView::isBot).findFirst().orElseThrow();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(url + "/bots/" + bot.playerId())
                        .header("Authorization", "Bearer host").header(header, key))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.seatedPlayers").value(1));
    }

    @ParameterizedTest @ValueSource(ints = {5, 10})
    void manualOpeningFreezesSeatsAndRequiresTheSeatedOwnerToStart(int count) throws Exception {
        var room = rooms.create(host, count, null, new RoomRules("DARK", 3, "RANDOM"), true);
        id = room.roomId();
        assertFalse(room.canStart());
        assertEquals("SEATS_INCOMPLETE", assertThrows(BusinessException.class, () -> games.dealRoles(host, id)).getCode());
        for (int seat = 2; seat <= count; seat++) {
            long member = newMember("manual-" + seat);
            rooms.join(member, room.roomCode(), null);
            rooms.seat(member, id, seat);
        }
        var viewer = newMember("manual-observer");
        rooms.join(viewer, room.roomCode(), null);
        assertTrue(rooms.current(host).canStart());
        assertEquals("INVALID_PHASE", assertThrows(BusinessException.class, () -> games.start(host, id, true)).getCode());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> games.dealRoles(viewer, id)).getCode());

        var json = new ObjectMapper();
        var jwt = mock(JwtService.class);
        var socket = new AvalonWebSocketHandler(jwt, repo, json);
        observeRoomEvents(socket);
        var watching = connect(socket, jwt, viewer);
        clearInvocations(watching);
        var first = games.dealRoles(host, id);
        assertNull(repo.game(id, false).orElseThrow().startedAt());
        assertPublicEvents(json, watching, "ROLE_DEALT");
        clearInvocations(watching);
        var assigned = repo.gamePlayers(id);
        var duplicate = otherClient.dealRoles(host, id);
        assertEquals(first.leaderPlayerId(), duplicate.leaderPlayerId());
        assertEquals(first.ladyHolderPlayerId(), duplicate.ladyHolderPlayerId());
        assertEquals(assigned, repo.gamePlayers(id));
        verify(watching, never()).sendMessage(any());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> games.myRole(viewer, id)).getCode());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> games.startConfirmedGame(viewer, id)).getCode());
        assertEquals("ROLES_UNCONFIRMED", assertThrows(BusinessException.class, () -> games.startConfirmedGame(host, id)).getCode());

        var last = assigned.getLast();
        assertEquals("INVALID_PHASE", assertThrows(BusinessException.class, () -> rooms.seat(viewer, id, 1)).getCode());
        assertEquals("INVALID_PHASE", assertThrows(BusinessException.class, () -> rooms.stand(last.userId(), id)).getCode());
        assertEquals("INVALID_PHASE", assertThrows(BusinessException.class, () -> rooms.removeMember(host, id, last.id())).getCode());
        assertEquals("INVALID_PHASE", assertThrows(BusinessException.class, () -> rooms.updateRules(host, id, RoomRules.DEFAULT)).getCode());
        assertEquals("INVALID_PHASE", assertThrows(BusinessException.class, () -> rooms.addBot(host, id)).getCode());
        for (var member : assigned) {
            assertFalse(games.myRole(member.userId(), id).confirmed());
            var confirmed = games.confirmRole(member.userId(), id);
            assertEquals("ROLE_CONFIRM", confirmed.phase());
            assertEquals(confirmed.confirmedPlayerIds(), games.confirmRole(member.userId(), id).confirmedPlayerIds());
            assertEquals(member.role().name(), games.myRole(member.userId(), id).roleCode());
        }
        assertEquals(count, games.state(viewer, id).confirmedPlayerIds().size());
        rooms.leave(viewer, id);
        assertEquals(count, games.state(host, id).confirmedPlayerIds().size());
        assertEquals("ROLE_CONFIRM", games.state(host, id).phase());
        assertEquals("TEAM_BUILDING", games.startConfirmedGame(host, id).phase());
        assertNotNull(repo.game(id, false).orElseThrow().startedAt());
        assertEquals(first.leaderPlayerId(), otherClient.startConfirmedGame(host, id).leaderPlayerId());
        assertEquals(assigned.stream().map(GamePlayerRow::role).toList(), repo.gamePlayers(id).stream().map(GamePlayerRow::role).toList());
    }

    @Test void concurrentReturnKeepsOldSettlementUntilTheNextDeal() throws Exception {
        start(10, new RoomRules("OPEN", 3, "RANDOM"));
        var room = rooms.current(host);
        long viewer = newMember("retained-viewer"), leaving = newMember("leaving-viewer");
        rooms.join(viewer, room.roomCode(), null);
        rooms.join(leaving, room.roomCode(), null);
        var assassin = players.stream().filter(p -> p.role() == Role.ASSASSIN).findFirst().orElseThrow();
        var merlin = players.stream().filter(p -> p.role() == Role.MERLIN).findFirst().orElseThrow();
        games.startAssassination(assassin.userId(), id);
        games.assassinate(assassin.userId(), id, merlin.id());
        var json = new ObjectMapper();
        var jwt = mock(JwtService.class);
        var socket = new AvalonWebSocketHandler(jwt, repo, json);
        observeRoomEvents(socket);
        var watching = connect(socket, jwt, viewer);
        clearInvocations(watching);

        var answer = race(() -> games.returnToLobby(host, id), () -> otherClient.returnToLobby(viewer, id));
        var next = assertInstanceOf(RoomService.RoomView.class, answer[0]);
        assertEquals(next.roomId(), assertInstanceOf(RoomService.RoomView.class, answer[1]).roomId());
        assertEquals(room.roomCode(), next.roomCode());
        assertEquals(room.roomRootId(), next.roomRootId());
        assertEquals(12, next.currentPlayers());
        var settling = players.get(1);
        var reviewing = players.get(2);
        var returned = players.get(3);
        assertEquals(id, rooms.viewedRoom(settling.userId(), id).currentGameId());
        assertEquals(id, history.replay(reviewing.userId(), id).gameId());
        assertEquals(next.roomId(), games.returnToLobby(returned.userId(), id).roomId());
        assertEquals(12, rooms.current(host).currentPlayers());
        for (var member : players) assertEquals(member.seatNo(), rooms.current(member.userId()).mySeatNo());
        assertNull(rooms.current(viewer).mySeatNo());
        assertEquals(id, rooms.viewedRoom(viewer, id).currentGameId());
        assertEquals("FINISHED", games.state(viewer, id).phase());
        assertNotNull(history.timeline(viewer, id));
        assertNotNull(history.replay(host, id));
        assertThrows(BusinessException.class, () -> history.replay(viewer, id));

        rooms.leave(leaving, id);
        assertNull(rooms.current(leaving));
        assertThrows(BusinessException.class, () -> games.returnToLobby(leaving, id));
        clearInvocations(watching);
        var dealt = games.dealRoles(host, next.roomId());
        var sent = ArgumentCaptor.forClass(TextMessage.class);
        verify(watching).sendMessage(sent.capture());
        var event = json.readTree(sent.getValue().getPayload());
        assertEquals("ROLE_DEALT", event.get("type").asText());
        assertEquals(next.roomId(), event.get("roomId").asLong());
        assertTrue(dealt.confirmedPlayerIds().isEmpty());
        assertThrows(BusinessException.class, () -> games.myRole(viewer, next.roomId()));
        assertEquals("FINISHED", games.state(viewer, id).phase());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> games.state(leaving, id)).getCode());
        long seatedExit = players.getLast().userId();
        assertEquals("ROOM_CHANGED", assertThrows(BusinessException.class, () -> rooms.leave(seatedExit, id)).getCode());
        assertEquals("ROOM_CHANGED", assertThrows(BusinessException.class, () -> rooms.leave(viewer, id)).getCode());
        assertEquals(players.getLast().seatNo(), rooms.current(seatedExit).mySeatNo());
        assertEquals(next.roomId(), rooms.current(host).roomId());
        assertEquals(dealt.confirmedCount(), games.state(host, next.roomId()).confirmedCount());
        for (var member : repo.gamePlayers(next.roomId())) games.confirmRole(member.userId(), next.roomId());
        assertEquals("TEAM_BUILDING", games.startConfirmedGame(host, next.roomId()).phase());
        assertEquals("ROOM_CHANGED", assertThrows(BusinessException.class, () -> rooms.leave(seatedExit, id)).getCode());
        assertEquals("TEAM_BUILDING", games.state(viewer, next.roomId()).phase());
        assertNotNull(history.replay(host, id));
        assertEquals(merlin.seatNo(), games.state(host, id).finalTargetSeatNo());
    }

    @Test void anOldSettlementLeaveAndNextDealSerializeWithoutCancellingAnOpening() throws Exception {
        start(5, new RoomRules("OPEN", 3, "RANDOM"));
        var assassin = players.stream().filter(p -> p.role() == Role.ASSASSIN).findFirst().orElseThrow();
        var merlin = players.stream().filter(p -> p.role() == Role.MERLIN).findFirst().orElseThrow();
        games.startAssassination(assassin.userId(), id);
        games.assassinate(assassin.userId(), id, merlin.id());
        long next = games.returnToLobby(host, id).roomId();
        long member = players.getLast().userId();
        var outcomes = race(() -> games.dealRoles(host, next), () -> {
            rooms.leave(member, id);
            return "LEFT";
        });
        assertEquals(next, rooms.current(host).roomId());
        if (outcomes[0] instanceof GameService.GameState dealt) {
            assertEquals("ROLE_CONFIRM", dealt.phase());
            assertEquals("ROOM_CHANGED", outcomes[1]);
            assertEquals(5, repo.gamePlayers(next).size());
            assertEquals(next, rooms.current(member).roomId());
        } else {
            assertEquals("SEATS_INCOMPLETE", outcomes[0]);
            assertEquals("LEFT", outcomes[1]);
            assertEquals("WAITING", rooms.current(host).status());
            assertNull(rooms.current(member));
        }
        assertEquals(id, history.replay(member, id).gameId());
    }

    private long newMember(String name) {
        return repo.insertUser("WECHAT", name, name);
    }

    private Object[] race(Callable<?> left, Callable<?> right) throws Exception {
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> attempt(gate, left));
            var b = pool.submit(() -> attempt(gate, right));
            gate.countDown();
            return new Object[]{a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)};
        }
    }

    private Object attempt(CountDownLatch gate, Callable<?> action) throws Exception {
        gate.await();
        try { return action.call(); }
        catch (BusinessException e) { return e.getCode(); }
    }

    @ParameterizedTest @CsvSource({"OPEN,5,SEQUENTIAL,5", "DARK,3,RANDOM,6", "OPEN,3,RANDOM,7", "DARK,5,SEQUENTIAL,8", "OPEN,5,RANDOM,9", "DARK,3,SEQUENTIAL,10"})
    void ordinaryVotesStayPrivateAndForcedDispatchCreatesNoBallots(String mode, int limit, String leaders, int count) {
        start(count, new RoomRules(mode, limit, leaders));
        int expectedDetails = mode.equals("OPEN") ? count : 0;
        for (int attempt = 1; attempt < limit; attempt++) {
            assertEquals(attempt, state().proposalNo());
            assertEquals(limit, state().maxRejections());
            propose();
            for (var p : players.subList(0, count - 1)) games.vote(p.userId(), id, VoteChoice.REJECT);
            var partial = state();
            assertEquals("TEAM_VOTING", partial.phase());
            assertEquals(count - 1, partial.votedPlayerIds().size());
            assertTrue(partial.votes().isEmpty());
            var live = history.timeline(host, id).proposals().getLast();
            assertTrue(live.votes().isEmpty());
            assertNull(live.rejectCount());
            games.vote(players.getLast().userId(), id, VoteChoice.APPROVE);
            var result = state().latestVoteResult();
            assertEquals(count - 1, result.rejectCount());
            assertEquals(1, result.approveCount());
            assertEquals(expectedDetails, result.votes().size());
            assertEquals(expectedDetails, history.timeline(host, id).proposals().getLast().votes().size());
            assertFalse(result.forced());
        }
        var before = state();
        long leader = member(before.leaderPlayerId()).userId();
        var team = players.stream().limit(before.requiredTeamSize()).map(GamePlayerRow::id).toList();
        var nonLeader = players.stream().filter(p -> p.userId() != leader).findFirst().orElseThrow();
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> games.submitTeam(nonLeader.userId(), id, team)).getCode());
        assertThrows(BusinessException.class, () -> games.submitTeam(leader, id, team.subList(1, team.size())));
        var draft = games.updateTeamDraft(leader, id, new GameService.TeamDraftRequest(team, before.missionNo(),
                before.proposalNo(), before.leaderPlayerId(), before.teamDraft().revision()));
        assertEquals("STALE_DRAFT", assertThrows(BusinessException.class, () -> games.submitTeam(leader, id,
                new GameService.TeamRequest(team, before.missionNo(), before.proposalNo(), before.leaderPlayerId(), draft.revision() - 1))).getCode());
        var dispatched = games.submitTeam(leader, id, new GameService.TeamRequest(team, before.missionNo(),
                before.proposalNo(), before.leaderPlayerId(), draft.revision()));
        assertEquals("MISSION_EXECUTING", dispatched.phase());
        assertTrue(dispatched.latestVoteResult().forced());
        assertEquals(count, dispatched.latestVoteResult().approveCount());
        assertEquals(0, dispatched.latestVoteResult().rejectCount());
        assertEquals(0, dispatched.voteCount());
        assertTrue(dispatched.votedPlayerIds().isEmpty());
        assertTrue(dispatched.latestVoteResult().votes().isEmpty());
        assertThrows(BusinessException.class, () -> games.vote(leader, id, VoteChoice.APPROVE));
        assertThrows(BusinessException.class, () -> games.submitTeam(leader, id, team));
        var recorded = history.timeline(host, id).proposals().getLast();
        assertTrue(recorded.forced());
        assertEquals(team.size(), recorded.teamSeatNos().size());
        assertTrue(recorded.votes().isEmpty());
        assertEquals(0, repo.voteCount(recorded.proposalId()));
        assertEquals(1, repo.missions(id).size());
        completeMission();
        assertEquals(0, state().consecutiveRejections());
        var merlin = players.stream().filter(p -> p.role() == Role.MERLIN).findFirst().orElseThrow();
        games.surrenderMerlin(merlin.userId(), id);
        var replay = history.replay(host, id);
        assertEquals(mode, replay.voteMode());
        assertTrue(replay.proposals().getLast().forced());
        assertTrue(replay.proposals().getLast().votes().isEmpty());
        assertEquals(1, replay.missions().size());
        var rematch = games.restart(host, id);
        assertEquals(mode, rematch.voteMode());
        assertEquals(limit, rematch.maxRejections());
        assertEquals(leaders, rematch.leaderMode());
        assertTrue(repo.game(rematch.roomId(), false).orElseThrow().leaderOrder().isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"SEQUENTIAL", "RANDOM"})
    void leaderCycleContinuesAcrossMandatoryApprovalAndMissionReset(String mode) {
        start(5, new RoomRules("DARK", 5, mode));
        List<Long> order = new ArrayList<>(repo.game(id, false).orElseThrow().leaderOrder());
        if (mode.equals("SEQUENTIAL")) {
            players.forEach(p -> order.add(p.id()));
            Collections.rotate(order, -order.indexOf(state().leaderPlayerId()));
        }
        assertEquals(5, order.size());
        assertEquals(new HashSet<>(players.stream().map(GamePlayerRow::id).toList()), new HashSet<>(order));
        for (int i = 0; i < 5; i++) {
            assertEquals(order.get(i), state().leaderPlayerId());
            propose();
            if (i < 4) vote(false);
        }
        assertEquals("MISSION_EXECUTING", state().phase());
        assertEquals(order.getLast(), state().leaderPlayerId());
        completeMission();
        assertEquals(2, state().missionNo());
        assertEquals(1, state().proposalNo());
        assertEquals(0, state().consecutiveRejections());
        assertEquals(order.getFirst(), state().leaderPlayerId());
        assertEquals(0, history.timeline(host,id).proposals().getLast().votes().size());
        assertEquals(1, history.timeline(host,id).missions().size());
    }

    @Test void thirdProposalCanPassAndLadyTransferAdvancesExactlyOnce() {
        start(10, new RoomRules("OPEN", 3, "RANDOM"));
        var order = repo.game(id,false).orElseThrow().leaderOrder();
        assertEquals(GameRulesEngine.initialLadyHolderSeat(state().leaderSeatNo(), 10), state().ladyHolderSeatNo());
        for (int i = 0; i < 2; i++) { propose(); vote(false); }
        propose(); completeMission();
        assertEquals(2, state().missionNo());
        assertEquals(1, state().proposalNo());
        assertEquals(order.get(3), state().leaderPlayerId());
        propose(); vote(true); completeMission();
        var s = state();
        assertEquals("LADY_OF_LAKE", s.phase());
        assertEquals(order.get(3), s.leaderPlayerId());
        long inspector = member(s.ladyHolderPlayerId()).userId();
        long target = games.state(inspector, id).ladyEligibleTargetIds().getFirst();
        games.inspectWithLady(inspector, id, target);
        assertThrows(BusinessException.class, () -> otherClient.inspectWithLady(inspector, id, target));
        assertEquals(3, state().missionNo());
        assertEquals(order.get(4), state().leaderPlayerId());
        assertEquals(order, new AvalonRepository(context.getBean(JdbcTemplate.class)).game(id,false).orElseThrow().leaderOrder());
    }

    @ParameterizedTest @ValueSource(strings = {"TEAM_BUILDING", "TEAM_VOTING", "MISSION_EXECUTING", "LADY_OF_LAKE", "ASSASSINATION"})
    void onlyMerlinCanSurrenderInEveryActivePhase(String phase) {
        start(10, new RoomRules("OPEN", 3, "RANDOM"));
        long spectator = newMember("surrender-viewer");
        rooms.join(spectator, rooms.current(host).roomCode(), null);
        var merlin = players.stream().filter(p -> p.role() == Role.MERLIN).findFirst().orElseThrow();
        var assassin = players.stream().filter(p -> p.role() == Role.ASSASSIN).findFirst().orElseThrow();
        switch (phase) {
            case "TEAM_VOTING" -> {
                propose();
                games.vote(host, id, VoteChoice.APPROVE);
            }
            case "MISSION_EXECUTING" -> { propose(); vote(true); }
            case "LADY_OF_LAKE" -> { playMission(false); playMission(false); }
            case "ASSASSINATION" -> {
                games.startAssassination(assassin.userId(), id);
                games.selectAssassinationTarget(assassin.userId(), id, merlin.id());
            }
            default -> {}
        }
        assertEquals(phase, state().phase());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> games.surrenderMerlin(assassin.userId(), id)).getCode());
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> games.surrenderMerlin(spectator, id)).getCode());
        var proposals = repo.proposals(id);
        var missions = repo.missions(id);
        var ending = games.surrenderMerlin(merlin.userId(), id);
        assertEquals("FINISHED", ending.phase());
        assertEquals("EVIL", ending.winner());
        assertEquals("MERLIN_SURRENDERED", ending.finishReason());
        assertNull(ending.finalTargetSeatNo());
        assertNotNull(repo.game(id, false).orElseThrow().finishedAt());
        assertEquals(proposals, repo.proposals(id));
        assertEquals(missions, repo.missions(id));
        assertEquals("MERLIN_SURRENDERED", games.state(spectator, id).finishReason());
        assertEquals("MERLIN_SURRENDERED", history.replay(merlin.userId(), id).finishReason());
        assertEquals("INVALID_PHASE", assertThrows(BusinessException.class, () -> games.surrenderMerlin(merlin.userId(), id)).getCode());
        var me = new com.avalon.game.me.MeService(repo, context.getBean(JdbcTemplate.class));
        assertEquals(1, me.stats(merlin.userId()).totalGames());
        long next = games.returnToLobby(host, id).roomId();
        assertThrows(BusinessException.class, () -> games.surrenderMerlin(merlin.userId(), id));
        assertEquals("WAITING", rooms.current(spectator).status());
        assertEquals(next, rooms.current(merlin.userId()).roomId());
    }

    @Test void merlinHostCannotSurrenderBeforePlayAndCanOncePlayStarts() {
        var waiting = rooms.create(host, 5, null, new RoomRules("OPEN", 3, "SEQUENTIAL"), true);
        id = waiting.roomId();
        assertThrows(BusinessException.class, () -> games.surrenderMerlin(host, id));
        for (int seat = 2; seat <= 5; seat++) {
            var player = newMember("opening-player-" + seat);
            rooms.join(player, waiting.roomCode(), null);
            rooms.seat(player, id, seat);
        }
        games.dealRoles(host, id);
        var owner = repo.player(id, host).orElseThrow();
        var formerMerlin = repo.gamePlayers(id).stream().filter(p -> p.role() == Role.MERLIN).findFirst().orElseThrow();
        repo.assignRole(id, formerMerlin.id(), owner.role());
        repo.assignRole(id, owner.id(), Role.MERLIN);
        assertEquals("INVALID_PHASE", assertThrows(BusinessException.class, () -> games.surrenderMerlin(host, id)).getCode());
        for (var player : repo.gamePlayers(id)) games.confirmRole(player.userId(), id);
        games.startConfirmedGame(host, id);
        assertEquals("MERLIN_SURRENDERED", games.surrenderMerlin(host, id).finishReason());
    }

    @Test void surrenderAndAssassinationCannotBothSettle() throws Exception {
        start(5, new RoomRules("DARK", 3, "RANDOM"));
        var merlin = players.stream().filter(p -> p.role() == Role.MERLIN).findFirst().orElseThrow();
        var assassin = players.stream().filter(p -> p.role() == Role.ASSASSIN).findFirst().orElseThrow();
        games.startAssassination(assassin.userId(), id);
        var outcomes = race(() -> games.surrenderMerlin(merlin.userId(), id),
                () -> otherClient.assassinate(assassin.userId(), id, merlin.id()));
        assertEquals(1, Arrays.stream(outcomes).filter(GameService.GameState.class::isInstance).count());
        assertEquals(1, Arrays.stream(outcomes).filter("INVALID_PHASE"::equals).count());
        assertTrue(Set.of("MERLIN_SURRENDERED", "EARLY_MERLIN_ASSASSINATED").contains(state().finishReason()));
        assertEquals("EVIL", state().winner());
    }

    @Test void surrenderAndFinalFailedMissionCannotBothSettle() throws Exception {
        start(5, new RoomRules("OPEN", 3, "SEQUENTIAL"));
        playMission(true);
        playMission(true);
        var merlin = players.stream().filter(p -> p.role() == Role.MERLIN).findFirst().orElseThrow();
        var evil = players.stream().filter(p -> p.role() == Role.ASSASSIN).findFirst().orElseThrow();
        var turn = state();
        games.submitTeam(member(turn.leaderPlayerId()).userId(), id, List.of(merlin.id(), evil.id()));
        vote(true);
        games.mission(merlin.userId(), id, MissionChoice.SUCCESS);
        var outcomes = race(() -> games.surrenderMerlin(merlin.userId(), id),
                () -> otherClient.mission(evil.userId(), id, MissionChoice.FAIL));
        assertEquals(1, Arrays.stream(outcomes).filter(GameService.GameState.class::isInstance).count());
        var result = state();
        assertTrue(Set.of("MERLIN_SURRENDERED", "THREE_FAILED_MISSIONS").contains(result.finishReason()));
        assertEquals("EVIL", result.winner());
        assertEquals(result.finishReason().equals("MERLIN_SURRENDERED") ? 2 : 3, result.evilScore());
    }

    @Test void forcedFourthMissionKeepsTwoFailureThreshold() {
        start(10, new RoomRules("OPEN", 3, "SEQUENTIAL"));
        for (int mission = 1; mission <= 3; mission++) {
            playMission(mission == 1);
            if (mission > 1) {
                var holder = member(state().ladyHolderPlayerId());
                var eligible = games.state(holder.userId(), id).ladyEligibleTargetIds();
                games.inspectWithLady(holder.userId(), id, eligible.getFirst());
            }
        }
        for (int i = 0; i < 2; i++) { propose(); vote(false); }
        var current = state();
        var evil = players.stream().filter(p -> p.role() == Role.ASSASSIN).findFirst().orElseThrow();
        var team = java.util.stream.Stream.concat(java.util.stream.Stream.of(evil.id()),
                players.stream().map(GamePlayerRow::id).filter(playerId -> playerId != evil.id())).limit(5).toList();
        var started = games.submitTeam(member(current.leaderPlayerId()).userId(), id, team);
        assertEquals("MISSION_EXECUTING", started.phase());
        assertEquals(2, repo.currentMission(id, 4).orElseThrow().failThreshold());
        for (long actor : team)
            games.mission(member(actor).userId(), id, actor == evil.id() ? MissionChoice.FAIL : MissionChoice.SUCCESS);
        assertEquals("ASSASSINATION", state().phase());
        assertEquals(1, state().latestMissionResult().failCount());
        assertEquals("SUCCESS", state().latestMissionResult().status());
    }

    @Test void racingLastBallotsResolveOnceAndBroadcastNoPersonalChoices() throws Exception {
        start(5, new RoomRules("DARK", 3, "RANDOM"));
        var order = repo.game(id, false).orElseThrow().leaderOrder();
        var emitted = new java.util.concurrent.CopyOnWriteArrayList<com.avalon.game.realtime.RoomEventPublisher.RoomEvent>();
        context.addApplicationListener(event -> {
            if (event instanceof org.springframework.context.PayloadApplicationEvent<?> payload
                    && payload.getPayload() instanceof com.avalon.game.realtime.RoomEventPublisher.RoomEvent roomEvent)
                emitted.add(roomEvent);
        });
        propose();
        for (var p : players.subList(0,4)) games.vote(p.userId(), id, VoteChoice.REJECT);
        var go = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Boolean> ballot = () -> {
                go.await();
                try { games.vote(players.getLast().userId(), id, VoteChoice.APPROVE); return true; }
                catch (BusinessException expected) { return false; }
            };
            var a = pool.submit(ballot);
            var b = pool.submit(ballot);
            go.countDown();
            assertNotEquals(a.get(), b.get());
        }
        assertEquals(2, state().proposalNo());
        assertEquals(order.get(1), state().leaderPlayerId());
        assertEquals(1, emitted.stream().filter(e -> "VOTE_COMPLETED".equals(e.type())).count());
        assertTrue(emitted.stream().allMatch(e -> e.teamDraft() == null));
    }

    @Test void hostCanSaveRulesAndMembersSeeCommittedSettings() throws Exception {
        var room = rooms.create(host, 5, null);
        long guest = repo.insertUser("WECHAT", "guest", "成员");
        rooms.join(guest, room.roomCode(), null);
        var jwt = mock(JwtService.class);
        when(jwt.parse("host")).thenReturn(host);
        when(jwt.parse("guest")).thenReturn(guest);
        var mvc = MockMvcBuilders.standaloneSetup(new RoomController(rooms))
                .setControllerAdvice(new GlobalExceptionHandler()).addInterceptors(new AuthInterceptor(jwt)).build();
        String url = "/api/avalon/room/" + room.roomId() + "/rules";
        String payload = """
                {"voteMode":"DARK","maxRejections":3,"leaderMode":"RANDOM"}
                """;
        var events = new ArrayList<com.avalon.game.realtime.RoomEventPublisher.RoomEvent>();
        context.addApplicationListener(event -> {
            if (event instanceof org.springframework.context.PayloadApplicationEvent<?> envelope
                    && envelope.getPayload() instanceof com.avalon.game.realtime.RoomEventPublisher.RoomEvent change)
                events.add(change);
        });
        mvc.perform(put(url).contentType("application/json").content(payload)).andExpect(status().isUnauthorized());
        mvc.perform(put(url).header("Authorization", "Bearer guest").contentType("application/json").content(payload))
                .andExpect(status().isForbidden());
        for (String invalid : List.of("{}", payload.replace("3", "3.5"), payload.replace("RANDOM", "WRONG"))) {
            mvc.perform(put(url).header("Authorization", "Bearer host").contentType("application/json").content(invalid))
                    .andExpect(status().isBadRequest());
        }
        assertTrue(events.isEmpty());
        mvc.perform(put(url).header("Authorization", "Bearer host").contentType("application/json").content(payload))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.voteMode").value("DARK"))
                .andExpect(jsonPath("$.data.maxRejections").value(3))
                .andExpect(jsonPath("$.data.leaderMode").value("RANDOM"));
        assertEquals(List.of("ROOM_RULES_UPDATED"), events.stream().map(e -> e.type()).toList());
        var joined = rooms.get(guest, room.roomId());
        assertEquals("DARK", joined.voteMode());
        assertEquals(3, joined.maxRejections());
        assertEquals("RANDOM", joined.leaderMode());
        assertEquals(5, joined.maxPlayers());
    }

    @Test void ruleUpdateAndStartSerializeOnTheSameRoom() throws Exception {
        var room = rooms.create(host, 5, null);
        for (int seat = 2; seat <= 5; seat++) {
            long user = repo.insertUser("WECHAT", "member" + seat, "成员" + seat);
            rooms.join(user, room.roomCode(), null);
            rooms.seat(user, room.roomId(), seat);
        }
        long gameId = room.roomId();
        var changed = new RoomRules("DARK", 3, "RANDOM");
        var ready = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var update = pool.submit(() -> {
                ready.await();
                try { rooms.updateRules(host, gameId, changed); return true; }
                catch (BusinessException error) {
                    assertEquals("INVALID_PHASE", error.getCode());
                    return false;
                }
            });
            var start = pool.submit(() -> { ready.await(); return games.start(host, gameId); });
            ready.countDown();
            var game = start.get();
            boolean updated = update.get();
            var persisted = repo.game(gameId, false).orElseThrow();
            assertEquals(updated ? changed : RoomRules.DEFAULT, persisted.rules());
            assertEquals(persisted.rules(), new RoomRules(game.voteMode(), game.maxRejections(), game.leaderMode()));
            assertEquals(updated ? 5 : 0, persisted.leaderOrder().size());
            assertThrows(BusinessException.class, () -> rooms.updateRules(host, gameId, changed));
        }
    }

    @Test void oldClientAndInvalidCreationRequests() throws Exception {
        var jwt = mock(JwtService.class);
        when(jwt.parse("host")).thenReturn(host);
        var mvc = MockMvcBuilders.standaloneSetup(new RoomController(rooms))
                .setControllerAdvice(new GlobalExceptionHandler()).addInterceptors(new AuthInterceptor(jwt)).build();
        for (String fragment : List.of("\"voteMode\":\"BAD\"", "\"maxRejections\":4", "\"maxRejections\":3.5",
                "\"maxRejections\":4294967299", "\"leaderMode\":\"OTHER\"")) {
            mvc.perform(post("/api/avalon/room/create").header("Authorization", "Bearer host")
                    .contentType("application/json").content("{\"maxPlayers\":5," + fragment + "}"))
                    .andExpect(status().isBadRequest());
        }
        long customHost = repo.insertUser("WECHAT", "custom", "自定义房主");
        when(jwt.parse("custom")).thenReturn(customHost);
        mvc.perform(post("/api/avalon/room/create").header("Authorization", "Bearer custom")
                .contentType("application/json").content("{\"maxPlayers\":5,\"voteMode\":\"DARK\",\"maxRejections\":3,\"leaderMode\":\"RANDOM\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.voteMode").value("DARK"))
                .andExpect(jsonPath("$.data.maxRejections").value(3)).andExpect(jsonPath("$.data.leaderMode").value("RANDOM"));
        mvc.perform(post("/api/avalon/room/create").header("Authorization", "Bearer host")
                .contentType("application/json").content("{\"maxPlayers\":5}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.voteMode").value("OPEN")).andExpect(jsonPath("$.data.maxRejections").value(5))
                .andExpect(jsonPath("$.data.leaderMode").value("SEQUENTIAL"));
    }
}
