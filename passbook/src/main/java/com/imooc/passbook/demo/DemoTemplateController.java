package com.imooc.passbook.demo;

import com.imooc.passbook.entity.Merchants;
import com.imooc.passbook.vo.PassTemplate;
import com.imooc.passbook.vo.Response;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Demo-profile substitute for the Kafka consumer: in the real profile the
 * merchants service publishes the template to the {@code merchants-template}
 * topic and {@code ConsumePassTemplate} stores it; in demo profile the
 * merchants service POSTs the same JSON here instead. Only exists with
 * {@code --spring.profiles.active=demo}.
 */
@Slf4j
@RestController
@Profile("demo")
@RequestMapping("/passbook/demo")
public class DemoTemplateController {

    private final DemoPassbookService passService;

    @Autowired
    public DemoTemplateController(DemoPassbookService passService) {
        this.passService = passService;
    }

    /** Merchant sync: replaces passbook reading the shared MySQL table. */
    @PostMapping("/merchant")
    public Response registerMerchant(@RequestBody Merchants merchant) {
        log.info("Demo Receive Merchant: {}", merchant);
        passService.registerMerchant(merchant);
        return Response.success();
    }

    @PostMapping("/template")
    public Response dropTemplate(@RequestBody PassTemplate passTemplate) {
        log.info("Demo Receive PassTemplate: {}", passTemplate);
        return passService.dropPassTemplateToHBase(passTemplate)
                ? Response.success()
                : Response.failure("DropPassTemplateToHBase Error");
    }
}
