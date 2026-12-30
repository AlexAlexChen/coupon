package com.imooc.passbook.demo;

import com.imooc.passbook.entity.Merchants;
import com.imooc.passbook.service.IFeedbackService;
import com.imooc.passbook.service.IGainPassTemplateService;
import com.imooc.passbook.service.IHBasePassService;
import com.imooc.passbook.service.IInventoryService;
import com.imooc.passbook.service.IUserPassService;
import com.imooc.passbook.service.IUserService;
import com.imooc.passbook.utils.RowKeyGenUtil;
import com.imooc.passbook.vo.Feedback;
import com.imooc.passbook.vo.GainPassTemplateRequest;
import com.imooc.passbook.vo.InventoryResponse;
import com.imooc.passbook.vo.Pass;
import com.imooc.passbook.vo.PassInfo;
import com.imooc.passbook.vo.PassTemplate;
import com.imooc.passbook.vo.PassTemplateInfo;
import com.imooc.passbook.vo.Response;
import com.imooc.passbook.vo.User;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.RandomStringUtils;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Demo-profile substitute for HBase + Redis.
 *
 * Active only with {@code --spring.profiles.active=demo}. It implements the
 * same service interfaces as the HBase/Redis-backed classes (which are
 * {@code @Profile("!demo")}) with in-memory maps, mirroring their semantics:
 * template row key = md5(merchantId + "_" + title), claim decrements the
 * template limit and enforces the validity window, redeem succeeds exactly
 * once per claimed pass (second redeem fails), user ids come from an atomic
 * counter standing in for the Redis INCR. State is per-process and resets on
 * restart, which is what a demo recording wants. Merchant records are
 * synced in-memory by the merchants service at template-drop time
 * (POST /passbook/demo/merchant) instead of being read from MySQL.
 */
@Slf4j
@Service
@Profile("demo")
public class DemoPassbookService implements IHBasePassService,
        IGainPassTemplateService, IUserPassService, IInventoryService,
        IUserService, IFeedbackService {

    /** merchant id -> merchant (stands in for the MySQL merchants table) */
    private final Map<Integer, Merchants> merchants = new ConcurrentHashMap<>();
    /** template rowKey -> template (stands in for HBase pb:passtemplate) */
    private final Map<String, PassTemplate> templates = new ConcurrentHashMap<>();
    /** claimed passes (stands in for HBase pb:pass) */
    private final List<Pass> passes = new CopyOnWriteArrayList<>();
    /** feedback rows (stands in for HBase pb:feedback) */
    private final List<Feedback> feedbacks = new CopyOnWriteArrayList<>();
    /** stands in for Redis INCR imooc-user-count */
    private final AtomicLong userCount = new AtomicLong(0);

    /** Called by DemoTemplateController when merchants drops a template. */
    public void registerMerchant(Merchants merchant) {
        merchants.put(merchant.getId(), merchant);
    }

    // ---- IHBasePassService: template ingest (Kafka consumer calls this
    // in the real profile; DemoTemplateController calls it in demo) ----
    @Override
    public boolean dropPassTemplateToHBase(PassTemplate passTemplate) {
        if (null == passTemplate) {
            return false;
        }
        String rowKey = RowKeyGenUtil.genPassTemplateRowKey(passTemplate);
        if (templates.putIfAbsent(rowKey, passTemplate) != null) {
            log.warn("RowKey {} is already exist!", rowKey);
            return false;
        }
        log.info("DemoDropPassTemplate: rowKey={} title={}", rowKey, passTemplate.getTitle());
        return true;
    }

    // ---- IGainPassTemplateService: claim ----
    @Override
    public synchronized Response gainPassTemplate(GainPassTemplateRequest request) {
        String passTemplateId = RowKeyGenUtil.genPassTemplateRowKey(request.getPassTemplate());
        PassTemplate passTemplate = templates.get(passTemplateId);
        if (null == passTemplate) {
            log.error("Gain PassTemplate Error: template {} not found", passTemplateId);
            return Response.failure("Gain PassTemplate Error!");
        }
        if (passTemplate.getLimit() <= 1 && passTemplate.getLimit() != -1) {
            return Response.failure("PassTemplate Limit Max!");
        }
        Date cur = new Date();
        if (!(cur.getTime() >= passTemplate.getStart().getTime()
                && cur.getTime() < passTemplate.getEnd().getTime())) {
            return Response.failure("PassTemplate ValidTime Error!");
        }
        if (passTemplate.getLimit() != -1) {
            passTemplate.setLimit(passTemplate.getLimit() - 1);
        }
        Pass pass = new Pass();
        pass.setUserId(request.getUserId());
        pass.setRowKey(RowKeyGenUtil.genPassRowKey(request));
        pass.setTemplateId(passTemplateId);
        // Real profile pops a merchant-uploaded token from a Redis set;
        // demo has no token pool, so mint one.
        pass.setToken(Boolean.TRUE.equals(passTemplate.getHasToken())
                ? "demo-token-" + UUID.randomUUID().toString() : "-1");
        pass.setAssignedDate(cur);
        pass.setConDate(null);
        passes.add(pass);
        return Response.success();
    }

    // ---- IUserPassService ----
    @Override
    public Response getUserPassInfo(Long userId) {
        return passInfo(userId, Boolean.FALSE);
    }

    @Override
    public Response getUserUsedPassInfo(Long userId) {
        return passInfo(userId, Boolean.TRUE);
    }

    @Override
    public Response getUserAllPassInfo(Long userId) {
        return passInfo(userId, null);
    }

    private Response passInfo(Long userId, Boolean used) {
        List<PassInfo> result = new ArrayList<>();
        for (Pass pass : passes) {
            if (!pass.getUserId().equals(userId)) {
                continue;
            }
            boolean isUsed = null != pass.getConDate();
            if (null != used && used != isUsed) {
                continue;
            }
            PassTemplate template = templates.get(pass.getTemplateId());
            if (null == template) {
                continue;
            }
            Merchants merchants = this.merchants.get(template.getId());
            if (null == merchants) {
                continue;
            }
            result.add(new PassInfo(pass, template, merchants));
        }
        return new Response(result);
    }

    @Override
    public synchronized Response userUsePass(Pass pass) {
        List<Pass> matches = new ArrayList<>();
        for (Pass p : passes) {
            if (p.getUserId().equals(pass.getUserId())
                    && p.getTemplateId().equals(pass.getTemplateId())
                    && null == p.getConDate()) {
                matches.add(p);
            }
        }
        if (matches.size() != 1) {
            log.error("UserUsePass Error: {} unused matches", matches.size());
            return Response.failure("UserUsePass Error");
        }
        matches.get(0).setConDate(new Date());
        return Response.success();
    }

    // ---- IInventoryService ----
    @Override
    public Response getInventoryInfo(Long userId) {
        List<String> claimedTemplateIds = new ArrayList<>();
        for (Pass p : passes) {
            if (p.getUserId().equals(userId)) {
                claimedTemplateIds.add(p.getTemplateId());
            }
        }
        Date cur = new Date();
        List<PassTemplateInfo> infos = new ArrayList<>();
        for (Map.Entry<String, PassTemplate> e : templates.entrySet()) {
            PassTemplate t = e.getValue();
            if (claimedTemplateIds.contains(e.getKey())) {
                continue;
            }
            if (!(t.getLimit() > 0 || t.getLimit() == -1)) {
                continue;
            }
            if (!(cur.getTime() >= t.getStart().getTime()
                    && cur.getTime() <= t.getEnd().getTime())) {
                continue;
            }
            Merchants merchants = this.merchants.get(t.getId());
            if (null != merchants) {
                infos.add(new PassTemplateInfo(t, merchants));
            }
        }
        return new Response(new InventoryResponse(userId, infos));
    }

    // ---- IUserService ----
    @Override
    public Response createUser(User user) {
        Long userId = Long.valueOf(userCount.incrementAndGet()
                + RandomStringUtils.randomNumeric(5));
        user.setId(userId);
        return new Response(user);
    }

    // ---- IFeedbackService ----
    @Override
    public Response createFeedback(Feedback feedback) {
        if (!feedback.validate()) {
            return Response.failure("Feedback Error");
        }
        feedbacks.add(feedback);
        return Response.success();
    }

    @Override
    public Response getFeedback(Long userId) {
        List<Feedback> result = new ArrayList<>();
        for (Feedback f : feedbacks) {
            if (f.getUserId().equals(userId)) {
                result.add(f);
            }
        }
        return new Response(result);
    }
}
