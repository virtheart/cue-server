package com.virtheart.palink.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.github.yulichang.base.MPJBaseServiceImpl;
import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.core.file.ObjectKeys;
import com.virtheart.palink.core.file.ObjectStore;
import com.virtheart.palink.entity.BuiltinAvatar;
import com.virtheart.palink.entity.vo.BuiltinAvatarVO;
import com.virtheart.palink.mapper.BuiltinAvatarMapper;
import com.virtheart.palink.service.BuiltinAvatarService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * {@link BuiltinAvatarService} 实现。
 *
 * <p>图从 jar 里来：内置头像是平台资产，随代码走版本控制，不放数据库也不放任何外部地址。
 * 清单靠扫 {@code classpath*:agents/*.png} 得到——文件名就是 name 与 key，再列一份常量清单
 * 就是第三份"哪些图存在"的口径，改图时漏改一处就会漂移。
 *
 * <p>原图直接落桶，不在这里压：内置图的展示档由读取侧的 {@code Rendition.THUMB} 现出（实测 216 宽那张
 * 只有 1 KB 量级），自己压一遍只会把"以后想换档"变成"得重新上传"。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BuiltinAvatarServiceImpl extends MPJBaseServiceImpl<BuiltinAvatarMapper, BuiltinAvatar>
        implements BuiltinAvatarService {

    /** jar 内的内置图位置，文件名即标识（{@code coder.png} → name {@code coder}）。 */
    private static final String RESOURCE_PATTERN = "classpath*:agents/*.png";

    private static final String CONTENT_TYPE_PNG = "image/png";

    private final ObjectStore objectStore;

    private final AvatarView avatarView;

    /**
     * 扫内置图 → 原样覆盖写进桶 → 按 key upsert 登记行。
     *
     * @return 登记或刷新的行数
     */
    @Override
    public int install() {
        List<Resource> resources = discover();
        int count = 0;
        for (Resource resource : resources) {
            String name = nameOf(resource);
            String key = ObjectKeys.BUILTIN_PREFIX + name + ".png";
            objectStore.put(key, read(resource), CONTENT_TYPE_PNG);
            upsert(name, key, count++);
        }
        if (resources.isEmpty()) {
            throw new BizException(500, "内置头像一个都没找到，检查 jar 里的 agents/ 目录");
        }
        log.info("内置头像安装完成，共 {} 张", count);
        return count;
    }

    /**
     * @param key 待引用的对象 key
     * @return 表里有这一行且启用
     */
    @Override
    public boolean registered(String key) {
        return count(Wrappers.<BuiltinAvatar>lambdaQuery()
                .eq(BuiltinAvatar::getAvatarKey, key)
                .eq(BuiltinAvatar::getEnabled, 1)) > 0;
    }

    /**
     * @param current 页码，从 1 开始
     * @param size    每页条数
     * @return 启用的内置头像，按 sort 升序
     */
    @Override
    public IPage<BuiltinAvatarVO> page(long current, long size) {
        return page(new Page<>(current, size), Wrappers.<BuiltinAvatar>lambdaQuery()
                        .eq(BuiltinAvatar::getEnabled, 1)
                        .orderByAsc(BuiltinAvatar::getSort)
                        .orderByAsc(BuiltinAvatar::getId))
                .convert(row -> new BuiltinAvatarVO(row.getId(), row.getName(), row.getAvatarKey(),
                        avatarView.url(row.getAvatarKey())));
    }

    /** 扫 jar 内的内置图并按文件名排序——sort 由字典序定死，重复执行才能得到同一份顺序。 */
    private List<Resource> discover() {
        try {
            Resource[] found = new PathMatchingResourcePatternResolver().getResources(RESOURCE_PATTERN);
            return Arrays.stream(found)
                    .filter(Resource::isReadable)
                    .sorted(Comparator.comparing(this::nameOf))
                    .toList();
        } catch (IOException e) {
            throw new BizException(500, "内置头像读取失败：" + e.getMessage());
        }
    }

    /** 文件名去掉扩展名就是标识。 */
    private String nameOf(Resource resource) {
        String filename = resource.getFilename();
        if (!StringUtils.hasText(filename)) {
            throw new BizException(500, "内置头像文件名取不到");
        }
        return filename.substring(0, filename.lastIndexOf('.'));
    }

    private byte[] read(Resource resource) {
        try (InputStream in = resource.getInputStream()) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new BizException(500, "内置头像读取失败：" + resource.getDescription());
        }
    }

    /** 按 key 判存：有行就只把 sort/enabled 拉回当前值（改图不需要动 name 之外的东西），没行就插。 */
    private void upsert(String name, String key, int sort) {
        BuiltinAvatar existing = getOne(Wrappers.<BuiltinAvatar>lambdaQuery()
                .eq(BuiltinAvatar::getAvatarKey, key), false);
        if (existing != null) {
            BuiltinAvatar update = new BuiltinAvatar();
            update.setId(existing.getId());
            update.setSort(sort);
            update.setEnabled(1);
            updateById(update);
            return;
        }
        BuiltinAvatar row = new BuiltinAvatar();
        row.setName(name);
        row.setAvatarKey(key);
        row.setSort(sort);
        row.setEnabled(1);
        save(row);
    }
}
