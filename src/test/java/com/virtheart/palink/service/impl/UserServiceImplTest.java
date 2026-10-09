package com.virtheart.palink.service.impl;

import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.core.file.DefaultAvatar;
import com.virtheart.palink.core.file.StorageProperties;
import com.virtheart.palink.core.file.StubObjectStore;
import com.virtheart.palink.core.security.RoleCache;
import com.virtheart.palink.entity.User;
import com.virtheart.palink.entity.dto.ProfileUpdateDTO;
import com.virtheart.palink.entity.dto.RegisterDTO;
import com.virtheart.palink.entity.dto.UserUpdateDTO;
import com.virtheart.palink.mapper.UserMapper;
import com.virtheart.palink.mapper.UserRoleMapper;
import com.virtheart.palink.service.BuiltinAvatarService;
import com.virtheart.palink.service.RoleService;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link UserServiceImpl#updateInfo} 与 {@link UserServiceImpl#updateProfile} 的头像归属接线，
 * 外加 {@link UserServiceImpl#register} 的默认头像接线：不起 Spring 上下文，只把 MyBatis 那层 mock 掉。
 *
 * <p>要钉的是「第二个入参是<b>操作者</b>，不是被改的那一行」：这两者在管理员改别人时才会分开，
 * 光看 {@code AvatarKeysTest} 与全量编译都挡不住有人把 {@code operatorId} 改回 {@code id}。
 * 用 {@link ArgumentCaptor} 看真正交给 {@code updateById} 的那个 avatar，才算把方向钉住。
 *
 * <p>注册那几条钉的是另一件事：头像从"必传"变成"可以不传、由服务端生成"之后，
 * 一次建号会变成<b>两次写</b>（先落空串，生成成功再补 key），而生成失败时必须只剩第一次写。
 *
 * <p>{@code baseMapper} 是 {@code @Autowired} 字段注入，单测里没有 Spring 来填，用
 * {@link ReflectionTestUtils} 塞一个 mock；{@code getById} / {@code updateById} 只经过它，
 * 用不到 SqlSession 与 TableInfo 缓存。
 *
 * <p>{@code @NotBlank} 那条约束也在这里钉：{@code spring-boot-starter-validation} 是 compile 依赖，
 * Hibernate Validator 本身就在 classpath 上，{@link Validation#buildDefaultValidatorFactory()} 不需要上下文。
 * 控制层有没有接上 {@code @Valid} 归真机验收，但"自助改头像不许改成空"这件事不必等真机。
 */
class UserServiceImplTest {

    /** 被改的那一行（别人的用户） */
    private static final long TARGET_ID = 19L;

    /** 当前登录的管理员，也是 /file/upload 那侧的命名空间主人 */
    private static final long ADMIN_ID = 1L;

    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    private UserMapper userMapper;

    private DefaultAvatar defaultAvatar;

    /** 每次 INSERT 当时那一行的头像值，见 {@link #stubInsertAssigning} */
    private String insertedAvatar;

    private UserServiceImpl service;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        defaultAvatar = mock(DefaultAvatar.class);
        StorageProperties storage = new StorageProperties();
        storage.setAvatarTtl(Duration.ofDays(7));
        storage.setContentTtl(Duration.ofHours(1));
        service = new UserServiceImpl(mock(RoleService.class), mock(UserRoleMapper.class), mock(RoleCache.class),
            // updateInfo 不展头像，给个真对象就行，省得再引一层 mock
            new AvatarView(new StubObjectStore(), storage), defaultAvatar, mock(BuiltinAvatarService.class));
        ReflectionTestUtils.setField(service, "baseMapper", userMapper);
        // getRequired(id) 只问这一行存在与否
        when(userMapper.selectById(TARGET_ID)).thenReturn(new User());
    }

    /** 让 {@code save()} 之后能拿到自增 id——默认头像的对象键里有这一段，INSERT 之前谁也不知道它是几。 */
    private void stubInsertAssigning(long id) {
        when(userMapper.insert(any(User.class))).thenAnswer(invocation -> {
            User row = invocation.getArgument(0, User.class);
            row.setId(id);
            // 当场抄一份：交给 insert 的就是 register 最后返回的那个实例，事后再从 captor 里读，
            // 读到的是被补过头像之后的值，"第一行落的是空串"这条就变成自证了。
            insertedAvatar = row.getAvatar();
            return 1;
        });
    }

    private static RegisterDTO registerDto(String avatar) {
        RegisterDTO dto = new RegisterDTO();
        dto.setUsername("alice");
        dto.setPassword("password123");
        dto.setAvatar(avatar);
        return dto;
    }

    private static UserUpdateDTO dtoWithAvatar(String avatar) {
        UserUpdateDTO dto = new UserUpdateDTO();
        dto.setAvatar(avatar);
        return dto;
    }

    private static ProfileUpdateDTO profileDto(String avatar) {
        ProfileUpdateDTO dto = new ProfileUpdateDTO();
        dto.setAvatar(avatar);
        return dto;
    }

    @Test
    void 管理员替别人换头像时认的是自己上传的key() {
        service.updateInfo(TARGET_ID, ADMIN_ID, dtoWithAvatar("users/1/202610/a.png"));

        ArgumentCaptor<User> update = ArgumentCaptor.forClass(User.class);
        verify(userMapper).updateById(update.capture());
        assertThat(update.getValue().getId()).isEqualTo(TARGET_ID);
        assertThat(update.getValue().getAvatar()).isEqualTo("users/1/202610/a.png");
    }

    @Test
    void 管理员拿别人命名空间的key落库前就被拒() {
        assertThatThrownBy(() -> service.updateInfo(TARGET_ID, ADMIN_ID, dtoWithAvatar("users/20/202610/a.png")))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("本人上传得到的对象 key");
        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    void 没给头像就保持原值这一列不碰() {
        service.updateInfo(TARGET_ID, ADMIN_ID, new UserUpdateDTO());

        // 全 null 时服务层空转（MyBatis-Plus 拼不出 SET 子句），一条 update 都不该发
        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    void 自助改头像只认自己的命名空间并回读最新行() {
        User oldRow = new User();
        oldRow.setId(19L);
        oldRow.setAvatar("users/19/202610/old.png");
        User newRow = new User();
        newRow.setId(19L);
        newRow.setAvatar("users/19/202610/new.png");
        // 两次 selectById 给两个<b>不同</b>实例：写前查的那份和写完回读的那份分得开，
        // 「回读最新行」这句话才算被验过——端上换完头像读的就是这个响应里的 avatar，
        // 实现要是把写前那份原样返回（先前两条 stub 打同一实例时就这样），这一格会红。
        when(userMapper.selectById(19L)).thenReturn(oldRow, newRow);

        User result = service.updateProfile(19L, profileDto("users/19/202610/new.png"));

        assertThat(result.getAvatar()).isEqualTo("users/19/202610/new.png");

        ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
        verify(userMapper).updateById(captor.capture());
        assertThat(captor.getValue().getId()).isEqualTo(19L);
        assertThat(captor.getValue().getAvatar()).isEqualTo("users/19/202610/new.png");
        // 交出去的那份只带 id + avatar：昵称/邮箱/手机号/状态都得是 null。
        // MyBatis-Plus 按 NOT_NULL 拼 SET 子句——非 null 的列才会进 SET，所以"这几列是 null"
        // 就是"自助接口不会替用户改别的东西、也不会把 status 递进去"这件事的落点。
        assertThat(captor.getValue().getNickname()).isNull();
        assertThat(captor.getValue().getEmail()).isNull();
        assertThat(captor.getValue().getPhone()).isNull();
        assertThat(captor.getValue().getStatus()).isNull();
    }

    @Test
    void 空白头像在校验层就被NotBlank挡下() {
        for (String blank : new String[] {null, "", "   "}) {
            Set<ConstraintViolation<ProfileUpdateDTO>> violations = VALIDATOR.validate(profileDto(blank));

            assertThat(violations).as("avatar=" + blank).hasSize(1);
            assertThat(violations.iterator().next().getMessage()).isEqualTo("头像不能为空");
        }
    }

    @Test
    void 空白头像真走到服务层同样是抛错且不写库() {
        assertThatThrownBy(() -> service.updateProfile(19L, profileDto("   ")))
                .isInstanceOf(BizException.class);
        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    void 自助改头像指向别人的key时拒且完全不写库() {
        when(userMapper.selectById(19L)).thenReturn(new User());

        ProfileUpdateDTO dto = new ProfileUpdateDTO();
        dto.setAvatar("users/20/202610/x.png");

        assertThatThrownBy(() -> service.updateProfile(19L, dto))
                .isInstanceOf(BizException.class);
        // any() 不带类型会在 BaseMapper 的 updateById(T)/updateById(Collection<T>) 两个重载间歧义
        verify(userMapper, never()).updateById(any(User.class));
    }

    /**
     * 注册不给头像 → 服务端生成一张默认头像。
     *
     * <p>写两次是这个形状的必然结果，不是疏忽：对象键必须是 {@code users/{userId}/…}，
     * 而 userId 要到 INSERT 回来才知道。所以第一行落的是空串，生成成功后才补上 key。
     * 断言里两次写都钉一遍，是防有人为了"少一次 update"把键改成 {@code avatars/{hash}.png}
     * 那种没有用户命名空间的形状——那会让按用户清理与配额失去落点。
     */
    @Test
    void 注册没给头像时生成默认头像并回填本人命名空间() {
        stubInsertAssigning(19L);
        when(defaultAvatar.generate(19L, "alice")).thenReturn("users/19/202610/gen.png");

        User result = service.register(registerDto("  "));

        assertThat(insertedAvatar).isEmpty();

        ArgumentCaptor<User> patch = ArgumentCaptor.forClass(User.class);
        verify(userMapper).updateById(patch.capture());
        assertThat(patch.getValue().getId()).isEqualTo(19L);
        assertThat(patch.getValue().getAvatar()).isEqualTo("users/19/202610/gen.png");
        // 补丁只带 id + avatar：NOT_NULL 策略下非 null 才进 SET，密码散列与 status 不该被递第二次
        assertThat(patch.getValue().getPassword()).isNull();
        assertThat(patch.getValue().getStatus()).isNull();
        // 返回的那份也要带 key：注册响应与随后的 /auth/login 之间，端上看到的是这个对象
        assertThat(result.getAvatar()).isEqualTo("users/19/202610/gen.png");
    }

    @Test
    void 注册给了key就照用不再生成() {
        stubInsertAssigning(19L);

        User result = service.register(registerDto("users/9/202610/mine.png"));

        assertThat(result.getAvatar()).isEqualTo("users/9/202610/mine.png");
        verify(defaultAvatar, never()).generate(anyLong(), anyString());
        verify(userMapper, never()).updateById(any(User.class));
    }

    /**
     * 第三方挂了不能把注册一起拖死：留空串，读取侧 {@link AvatarView#url} 给 null，
     * 端上退回首字占位。空串同时满足 {@code avatar NOT NULL}，不需要为它再放宽列。
     */
    @Test
    void 生成拿不到图时注册照样成功并留空头像() {
        stubInsertAssigning(19L);
        when(defaultAvatar.generate(19L, "alice")).thenReturn("");

        User result = service.register(registerDto(null));

        assertThat(result.getAvatar()).isEmpty();
        verify(userMapper, never()).updateById(any(User.class));
    }

    /** 头像不再是注册的必填项：其余字段合规时，一条约束都不该违反。 */
    @Test
    void 注册入参允许不给头像() {
        assertThat(VALIDATOR.validate(registerDto(null))).isEmpty();
    }
}
