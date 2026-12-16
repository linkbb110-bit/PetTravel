package com.nfu.pettravel.member;

import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.common.annotation.AdminOnly;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.service.SysUserService;
import com.nfu.pettravel.utils.UserContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@Validated
class MemberController {
    private final MemberJourney journey;
    private final CheckinService checkins;
    private final MemberFiles files;
    private final SysUserService users;
    private final JdbcTemplate jdbc;
    private final boolean reviewRequired;

    MemberController(MemberJourney journey, CheckinService checkins, MemberFiles files, SysUserService users,
                     JdbcTemplate jdbc, @Value("${pettravel.members.review-required:false}") boolean reviewRequired) {
        this.journey = journey;
        this.checkins = checkins;
        this.files = files;
        this.users = users;
        this.jdbc = jdbc;
        this.reviewRequired = reviewRequired;
    }

    @GetMapping("/api/member/profile")
    ApiResponse<Profile> profile() {
        return ApiResponse.success(jdbc.queryForObject("SELECT id,username,phone FROM sys_user WHERE id=?",
                (rs, row) -> new Profile(rs.getString(1), rs.getString(2), rs.getString(3), reviewRequired), owner()));
    }

    @PutMapping("/api/member/profile")
    ApiResponse<Void> updateProfile(@Valid @RequestBody Contact contact) {
        jdbc.update("UPDATE sys_user SET phone=?,update_time=CURRENT_TIMESTAMP WHERE id=? AND is_deleted=0",
                contact.phone() == null || contact.phone().isBlank() ? null : contact.phone(), owner());
        return ApiResponse.success();
    }

    @PostMapping("/api/member/password")
    ApiResponse<Void> password(@Valid @RequestBody PasswordChange change) {
        users.changePassword(change.currentPassword(), change.newPassword());
        return ApiResponse.success();
    }

    @GetMapping("/api/favorites")
    ApiResponse<List<Map<String, Object>>> favorites(
            @RequestParam(defaultValue = "9223372036854775807") @Positive long before) {
        return ApiResponse.success(journey.favorites(owner(), before));
    }

    @PostMapping("/api/favorites/{id}")
    ApiResponse<Void> favorite(@PathVariable @Positive long id) {
        journey.favorite(owner(), id);
        return ApiResponse.success();
    }

    @DeleteMapping("/api/favorites/{id}")
    ApiResponse<Void> removeFavorite(@PathVariable @Positive long id) {
        journey.removeFavorite(owner(), id);
        return ApiResponse.success();
    }

    @PostMapping(value = "/api/member/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResponse<UUID> upload(@RequestParam("file") MultipartFile data) {
        return ApiResponse.success(files.upload(owner(), data));
    }

    @GetMapping("/api/member/files/{id}")
    ResponseEntity<byte[]> read(@PathVariable UUID id) {
        MemberFiles.Image image = files.download(owner(), UserContext.getRole() == UserRole.ADMIN, id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType(image.type()))
                .header("X-Content-Type-Options", "nosniff")
                .headers(headers -> headers.setContentDisposition(ContentDisposition.attachment()
                        .filename(image.type().equals("image/png") ? "qualification.png" : "qualification.jpg").build()))
                .body(image.bytes());
    }

    @GetMapping("/api/member/notices")
    ApiResponse<List<MemberJourney.Notice>> notices(
            @RequestParam(defaultValue = "9223372036854775807") @Positive long before) {
        return ApiResponse.success(journey.reminders(owner(), before));
    }

    @PostMapping("/api/member/notices/{id}/read")
    ApiResponse<Void> readNotice(@PathVariable @Positive long id) {
        journey.readNotice(owner(), id);
        return ApiResponse.success();
    }

    @GetMapping("/api/member/orders/{id}/check-in")
    ResponseEntity<ApiResponse<CheckinService.Pass>> pass(@PathVariable @Positive long id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(checkins.pass(owner(), id)));
    }

    @AdminOnly
    @PostMapping("/api/admin/operations/check-in")
    ApiResponse<String> redeem(@Valid @RequestBody Credential credential) {
        return ApiResponse.success(checkins.redeem(owner(), credential.code()));
    }

    @PutMapping("/api/member/orders/{id}/review")
    ApiResponse<Void> review(@PathVariable @Positive long id, @Valid @RequestBody Rating body) {
        journey.review(owner(), id, body.rating(), body.comment().strip());
        return ApiResponse.success();
    }

    @GetMapping("/api/member/routes/{id}/reviews")
    ApiResponse<List<MemberJourney.Review>> reviews(@PathVariable @Positive long id,
            @RequestParam(defaultValue = "9223372036854775807") @Positive long before) {
        return ApiResponse.success(journey.routeReviews(id, before));
    }

    private long owner() {
        Long user = UserContext.getUserId();
        if (user == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return user;
    }

    record Profile(String id, String username, String phone, boolean reviewRequired) { }
    record Contact(@Pattern(regexp = "(?:\\+?[0-9]{7,18})?") String phone) { }
    record PasswordChange(@NotBlank @Size(max = 100) String currentPassword,
                          @NotBlank @Size(min = 8, max = 72) String newPassword) { }
    record Credential(@NotBlank @Pattern(regexp = "[1-9][0-9]{0,18}\\.[a-f0-9]{64}") String code) { }
    record Rating(@NotNull @Min(1) @Max(5) Integer rating, @NotBlank @Size(max = 500) String comment) { }
}
