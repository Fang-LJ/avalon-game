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

    @Test void liveLadyHttpShowsTheSamePathAndOnlyTheAuthenticatedHoldersInspection() throws Exception {
        start(10, new RoomRules("DARK", 3, "SEQUENTIAL"));
        var two = players.get(1);
        var nine = players.get(8);
        var seven = players.get(6);
        repo.updateLadyHolder(id, two.id());
        repo.assignRole(id, nine.id(), Role.MORGANA);
        repo.assignRole(id, seven.id(), Role.LOYAL_SERVANT);
        var jwt = mock(JwtService.class);
        var json = new ObjectMapper();
        var socket = new AvalonWebSocketHandler(jwt, repo, json);
        observeRoomEvents(socket);
        var holderSocket = connect(socket, jwt, two.userId());
        var targetSocket = connect(socket, jwt, nine.userId());
        for (int mission = 1; mission <= 3; mission++) {
            propose();
            vote(true);
            completeMission();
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
        rooms.addBot(host, lobby.roomId());
        assertNull(rooms.stand(host, lobby.roomId()).mySeatNo());
        assertTrue(rooms.current(host).host());
        assertEquals("ACTIVE_ROOM_EXISTS", assertThrows(BusinessException.class, () -> rooms.create(host, 5, null)).getCode());
        assertEquals(1, rooms.seat(host, lobby.roomId(), 1).mySeatNo());
        assertEquals(2, rooms.get(member, lobby.roomId()).mySeatNo());
        rooms.leave(host, lobby.roomId());
        assertTrue(rooms.current(member).host());
        assertNull(rooms.current(host));
        assertEquals(2, rooms.current(member).mySeatNo());
        rooms.leave(member, lobby.roomId());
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
        for (int seat = 2; seat <= 5; seat++)
            rooms.join(repo.insertUser("WECHAT", "opening" + seat, "玩家" + seat), created.roomCode(), null);
        games.start(host, id);
        players = repo.players(id);
        return created;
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

    @ParameterizedTest @CsvSource({"OPEN,5,SEQUENTIAL", "DARK,3,RANDOM"})
    void everyBallotStillRequiredAndDarkDirectionsStayPrivateThroughReplay(String mode, int limit, String leaders) {
        start(5, new RoomRules(mode, limit, leaders));
        int expectedDetails = mode.equals("OPEN") ? 5 : 0;
        for (int attempt = 1; attempt <= limit; attempt++) {
            assertEquals(attempt, state().proposalNo());
            assertEquals(limit, state().maxRejections());
            long leader = state().leaderPlayerId();
            propose();
            for (var p : players.subList(0, 4)) games.vote(p.userId(), id, VoteChoice.REJECT);
            var partial = state();
            assertEquals("TEAM_VOTING", partial.phase());
            assertEquals(4, partial.votedPlayerIds().size());
            assertTrue(partial.votes().isEmpty());
            var live = history.timeline(host, id).proposals().getLast();
            assertTrue(live.votes().isEmpty());
            assertNull(live.rejectCount());
            games.vote(players.getLast().userId(), id, VoteChoice.APPROVE);
            var result = state().latestVoteResult();
            assertEquals(4, result.rejectCount());
            assertEquals(1, result.approveCount());
            assertEquals(expectedDetails, result.votes().size());
            assertEquals(expectedDetails, history.timeline(host, id).proposals().getLast().votes().size());
            if (attempt == limit) assertEquals(leader, state().leaderPlayerId());
        }
        assertEquals("EVIL", state().winner());
        assertEquals(limit == 3 ? "THREE_REJECTED_TEAMS" : "FIVE_REJECTED_TEAMS", state().finishReason());
        assertEquals(expectedDetails, state().votes().size());
        var replay = history.replay(host, id);
        assertEquals(mode, replay.voteMode());
        for (var proposal : replay.proposals()) {
            assertEquals(expectedDetails, proposal.votes().size());
            assertEquals(List.of(1, 2), proposal.teamSeatNos());
            assertEquals(5, repo.votes(proposal.proposalId()).size());
        }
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
            vote(i == 4);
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
        propose(); vote(true); completeMission();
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
        for (int seat = 2; seat <= 5; seat++)
            rooms.join(repo.insertUser("WECHAT", "member" + seat, "成员" + seat), room.roomCode(), null);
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
