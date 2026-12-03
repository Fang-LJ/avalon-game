package com.avalon.game.room;

import com.avalon.game.auth.LoginUserContext;
import com.avalon.game.common.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/avalon/room")
public class RoomController {
    private final RoomService service;
    public RoomController(RoomService service) { this.service = service; }
    @PostMapping("/create") public ApiResponse<RoomService.RoomView> create(@Valid @RequestBody RoomService.CreateRequest request,
            @RequestHeader(value = "X-Avalon-Room-UI", required = false) String roomUi) {
        return ApiResponse.success(service.create(LoginUserContext.require(), request.maxPlayers(), request.nickname(), request.rules(), "3.7".equals(roomUi)));
    }
    @PutMapping("/{roomId}/rules") public ApiResponse<RoomService.RoomView> updateRules(
            @PathVariable long roomId, @RequestBody RoomService.RulesRequest request) {
        return ApiResponse.success(service.updateRules(LoginUserContext.require(), roomId, request.rules()));
    }
    @PostMapping("/join") public ApiResponse<RoomService.RoomView> join(@Valid @RequestBody RoomService.JoinRequest request) {
        // An old invitation page may request a seat if this response claims the room is still waiting.
        return ApiResponse.success(service.join(LoginUserContext.require(), request.roomCode(), request.roomRootId(), request.fromInvite()));
    }
    @PostMapping("/{roomId}/leave") public ApiResponse<Void> leave(@PathVariable long roomId) {
        service.leave(LoginUserContext.require(), roomId); return ApiResponse.success(null);
    }
    @PostMapping("/{roomId}/seat") public ApiResponse<RoomService.RoomView> seat(
            @PathVariable long roomId, @RequestBody RoomService.SeatRequest request) {
        return ApiResponse.success(service.seat(LoginUserContext.require(), roomId, request.seatNo()));
    }
    @PostMapping("/{roomId}/stand") public ApiResponse<RoomService.RoomView> stand(@PathVariable long roomId) {
        return ApiResponse.success(service.stand(LoginUserContext.require(), roomId));
    }
    @GetMapping("/current") public ApiResponse<RoomService.RoomView> current() { return ApiResponse.success(service.current(LoginUserContext.require())); }
    @GetMapping("/invite-preview") public ApiResponse<RoomService.InvitePreview> preview(@RequestParam String roomCode) {
        var preview = service.preview(LoginUserContext.require(), roomCode);
        if (!preview.member() && "WAITING".equals(preview.status()))
            throw new com.avalon.game.common.BusinessException("INVITE_EXPIRED", "邀请已失效，请向好友获取新的邀请或输入房间号");
        return ApiResponse.success(preview);
    }
    @PostMapping("/{roomId}/bots") public ApiResponse<RoomService.RoomView> addBot(@PathVariable long roomId,
            @RequestHeader(value = RoomService.DEVELOPER_BOT_HEADER, required = false) String developerKey) {
        return ApiResponse.success(service.addBot(LoginUserContext.require(), roomId, developerKey));
    }
    @DeleteMapping("/{roomId}/bots/{playerId}") public ApiResponse<RoomService.RoomView> removeBot(@PathVariable long roomId,
            @PathVariable long playerId,
            @RequestHeader(value = RoomService.DEVELOPER_BOT_HEADER, required = false) String developerKey) {
        return ApiResponse.success(service.removeBot(LoginUserContext.require(), roomId, playerId, developerKey));
    }
    @DeleteMapping("/{roomId}/members/{playerId}") public ApiResponse<RoomService.RoomView> removeMember(
            @PathVariable long roomId, @PathVariable long playerId) {
        return ApiResponse.success(service.removeMember(LoginUserContext.require(), roomId, playerId));
    }
    @GetMapping("/{roomId}") public ApiResponse<RoomService.RoomView> get(@PathVariable long roomId,
            @RequestHeader(value = "X-Avalon-Room-UI", required = false) String roomUi,
            @RequestHeader(value = RoomService.DEVELOPER_BOT_HEADER, required = false) String developerKey) {
        long userId = LoginUserContext.require();
        var room = "3.7".equals(roomUi) ? service.viewedRoom(userId, roomId) : service.get(userId, roomId);
        // Older screens can still show the seats and offer leave, without fetching a nonexistent private role.
        if (roomUi == null) return ApiResponse.success(room.forLegacyClient());
        return ApiResponse.success(developerKey == null ? room : service.forDeveloperBotClient(room, userId, developerKey));
    }
}
