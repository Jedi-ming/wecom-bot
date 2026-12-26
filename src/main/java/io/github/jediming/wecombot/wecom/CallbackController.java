package io.github.jediming.wecombot.wecom;

import io.github.jediming.wecombot.chat.SyncService;
import me.chanjar.weixin.cp.util.crypto.WxCpCryptUtil;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.util.Map;

@RestController
@RequestMapping(value = "/wecom/kf/callback", produces = "text/plain;charset=UTF-8")
@Conditional(WecomConfiguration.Kf.class)
public class CallbackController {
    private final WxCpCryptUtil crypto;
    private final SyncService sync;

    public CallbackController(WxCpCryptUtil crypto, SyncService sync) {
        this.crypto = crypto;
        this.sync = sync;
    }

    @GetMapping
    public ResponseEntity<String> verify(@RequestParam Map<String, String> params) {
        String echo = decrypt(params, params.get("echostr"));
        return echo == null ? ResponseEntity.status(403).build() : ResponseEntity.ok(echo);
    }

    @PostMapping
    public ResponseEntity<String> receive(@RequestParam Map<String, String> params,
                                          @RequestBody(required = false) String body) {
        String plain = decrypt(params, field(parse(body), "Encrypt"));
        if (plain == null) return ResponseEntity.status(403).build();
        Element event = parse(plain);
        if (event == null) return ResponseEntity.badRequest().build();
        if ("kf_msg_or_event".equals(field(event, "Event"))) {
            String account = field(event, "OpenKfId");
            String token = field(event, "Token");
            if (!StringUtils.hasText(account) || !StringUtils.hasText(token)) {
                return ResponseEntity.badRequest().build();
            }
            try {
                sync.trigger(account, token);
            } catch (RuntimeException failure) {
                return ResponseEntity.status(500).build();
            }
        }
        return ResponseEntity.ok("success");
    }

    private String decrypt(Map<String, String> params, String encrypted) {
        String sig = params.get("msg_signature"), ts = params.get("timestamp"), nonce = params.get("nonce");
        if (!StringUtils.hasText(sig) || !StringUtils.hasText(ts)
                || !StringUtils.hasText(nonce) || !StringUtils.hasText(encrypted)) return null;
        try {
            return crypto.decryptContent(sig, ts, nonce, encrypted);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static Element parse(String body) {
        if (!StringUtils.hasText(body)) return null;
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            DocumentBuilder parser = factory.newDocumentBuilder();
            parser.setErrorHandler(new DefaultHandler());
            Element root = parser.parse(new InputSource(new StringReader(body))).getDocumentElement();
            return "xml".equals(root.getTagName()) ? root : null;
        } catch (Exception invalid) {
            return null;
        }
    }

    private static String field(Element xml, String name) {
        if (xml == null) return null;
        NodeList nodes = xml.getElementsByTagName(name);
        return nodes.getLength() == 1 && nodes.item(0).getParentNode() == xml
                ? nodes.item(0).getTextContent().trim() : null;
    }
}
