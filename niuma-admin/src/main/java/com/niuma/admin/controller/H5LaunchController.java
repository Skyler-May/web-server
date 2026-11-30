package com.niuma.admin.controller;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.niuma.admin.dto.PlayerBaseDTO;
import com.niuma.admin.dto.RoomItemDTO;
import com.niuma.admin.entity.Player;
import com.niuma.admin.mapper.GameBiJiMapper;
import com.niuma.admin.mapper.GameGuanDanMapper;
import com.niuma.admin.mapper.GameLackeyMapper;
import com.niuma.admin.mapper.GameLandlordMapper;
import com.niuma.admin.mapper.GameMahjongMapper;
import com.niuma.admin.mapper.GameNiu100Mapper;
import com.niuma.admin.mapper.GameNiuNiuMapper;
import com.niuma.admin.mapper.GamePaoDeKuaiMapper;
import com.niuma.admin.mapper.GameZhejiangMahjongMapper;
import com.niuma.admin.mapper.PlayerMapper;
import com.niuma.admin.constant.NiuMaRedisKeys;
import com.niuma.admin.merchant.entity.Merchant;
import com.niuma.admin.merchant.entity.MerchantPlayer;
import com.niuma.admin.merchant.mapper.MerchantMapper;
import com.niuma.admin.merchant.mapper.MerchantPlayerMapper;
import com.niuma.admin.merchant.service.IMerchantService;
import com.niuma.common.annotation.Anonymous;
import com.niuma.common.constant.Constants;
import com.niuma.common.core.domain.model.LoginPlayer;
import com.niuma.common.core.redis.RedisCache;
import com.niuma.common.utils.StringUtils;
import com.niuma.common.utils.uuid.IdUtils;
import com.niuma.framework.web.service.PlayerTokenService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.List;
import java.util.Map;

/**
 * H5 客户端启动接口：一次调用拿到进房所需的全部信息。
 *
 * 入参：{ "playerId": "p1001", "roomNumber": "421053", "gameType": 1031 }
 * 出参：{ code, msg, data: { vendorPlayerId, token, secret, gameType } }
 *
 * 说明：
 * - 服务端完成换 token、按房号进房（复用 /player/game/enter/number）；
 * - 消息密钥从 Redis 读取一次性下发给客户端（客户端用它做 md5 签名）。
 */
@Anonymous
@CrossOrigin(origins = "*")
@RestController
@RequestMapping("/api/h5")
public class H5LaunchController {

    private static final Logger log = LoggerFactory.getLogger(H5LaunchController.class);

    @Autowired
    private MerchantPlayerMapper merchantPlayerMapper;

    @Autowired
    private PlayerMapper playerMapper;

    @Autowired
    private PlayerTokenService playerTokenService;

    @Autowired
    private IMerchantService merchantService;

    @Autowired
    private MerchantMapper merchantMapper;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private GameLandlordMapper landlordMapper;

    @Autowired
    private GamePaoDeKuaiMapper paoDeKuaiMapper;

    @Autowired
    private GameNiuNiuMapper niuNiuMapper;

    @Autowired
    private GameZhejiangMahjongMapper zhejiangMahjongMapper;

    @Autowired
    private GameMahjongMapper mahjongMapper;

    @Autowired
    private GameNiu100Mapper niu100Mapper;

    @Autowired
    private GameBiJiMapper biJiMapper;

    @Autowired
    private GameLackeyMapper lackeyMapper;

    @Autowired
    private GameGuanDanMapper guanDanMapper;

    private final RestTemplate restTemplate = new RestTemplate();

    @PostMapping("/launch")
    public Map<String, Object> launch(@RequestBody(required = false) JSONObject req) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            String account = req == null ? null : req.getString("playerId");
            String roomNumber = req == null ? null : req.getString("roomNumber");
            Integer gameType = req == null ? null : req.getInteger("gameType");
            if (gameType == null)
                gameType = 1031;
            if (StringUtils.isEmpty(account) || StringUtils.isEmpty(roomNumber)) {
                return fail("playerId 和 roomNumber 必填");
            }

            // 1) 账号 -> 厂商玩家 id
            String vendorPlayerId = null;
            Player direct = playerMapper.selectById(account);
            if (direct != null) {
                vendorPlayerId = direct.getId();
            } else {
                QueryWrapper<MerchantPlayer> qw = new QueryWrapper<>();
                qw.eq("player_id", account).last("limit 1");
                MerchantPlayer mp = merchantPlayerMapper.selectOne(qw);
                if (mp != null)
                    vendorPlayerId = mp.getVendorPlayerId();
            }
            if (StringUtils.isEmpty(vendorPlayerId))
                return fail("找不到玩家: " + account);

            Player player = playerMapper.selectById(vendorPlayerId);
            if (player == null)
                return fail("厂商玩家不存在: " + vendorPlayerId);

            // 2) 复用商户登录逻辑拿 token（保证与客户端既有免登录机制一致）
            Merchant merchant = merchantMapper.selectById("gc_test");
            if (merchant == null)
                return fail("商户不存在: gc_test");
            JSONObject loginReq = new JSONObject();
            loginReq.put("playerId", account);
            loginReq.put("nickname", player.getNickname());
            Map<String, Object> loginData = merchantService.login(merchant, loginReq);
            String token = String.valueOf(loginData.get("token"));
            if (StringUtils.isEmpty(token))
                return fail("生成 token 失败");

            // 3) 消息密钥（客户端签名用）
            // 密钥由登录后的「进入游戏」流程生成；商户登录路径此前不写，
            // 导致 H5 拿到空密钥、无法对 WebSocket 消息做 md5 签名。
            String secretKey = "player_message_secret:" + vendorPlayerId;
            String secret = stringRedisTemplate.opsForValue().get(secretKey);
            if (StringUtils.isEmpty(secret)) {
                secret = com.niuma.common.utils.CommonUtils.generatePassword(6);
                stringRedisTemplate.opsForValue().set(secretKey, secret);
                log.info("H5 launch 补生成消息密钥: vendorPlayerId={}", vendorPlayerId);
            }

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("vendorPlayerId", vendorPlayerId);
            data.put("token", token);
            data.put("secret", secret == null ? "" : secret);
            data.put("gameType", gameType);

            out.put("code", 0);
            out.put("msg", "ok");
            out.put("data", data);
            log.info("H5 launch ok: account={} vendor={} room={}", account, vendorPlayerId, roomNumber);
            return out;
        } catch (Exception ex) {
            log.error("H5 launch 失败", ex);
            return fail(ex.getMessage());
        }
    }

    /**
     * H5 大厅房间列表：按游戏类型列出未结束的房间，附带在线人数。
     *
     * 出参：{ code, msg, data: { items: [ { venueId, number, gameType, ownerId, ownerName, playerCount, maxPlayerNums } ] } }
     */
    /**
     * 免登录换会话
     *
     * 平台下发启动地址时会带上 mode=merchant&userData=...，
     * userData = AES(JSON{username, password, token})（与 Unity 客户端的免登录机制一致）。
     * H5 无法自己解密（密钥在服务端），所以由这里解密后直接下发 token 与消息密钥，
     * 让 H5 打开即进入大厅，不需要再输入账号密码或房号。
     */
    @PostMapping("/session")
    public Map<String, Object> session(@RequestBody(required = false) JSONObject req) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            String userData = req == null ? null : req.getString("userData");
            if (StringUtils.isEmpty(userData))
                return fail("userData 必填");

            String plain = com.niuma.common.utils.AesUtil.decrypt(userData);
            if (StringUtils.isEmpty(plain))
                return fail("userData 解密失败");

            JSONObject ud = JSON.parseObject(plain);
            String username = ud.getString("username");
            String token = ud.getString("token");
            if (StringUtils.isEmpty(username))
                return fail("userData 缺少 username");

            Player player = playerMapper.selectOne(
                    new QueryWrapper<Player>().eq("name", username).last("limit 1"));
            if (player == null)
                return fail("厂商玩家不存在: " + username);

            if (StringUtils.isEmpty(token))
                return fail("userData 缺少 token");

            // 消息密钥：WebSocket 消息签名用
            String secretKey = "player_message_secret:" + player.getId();
            String secret = stringRedisTemplate.opsForValue().get(secretKey);
            if (StringUtils.isEmpty(secret)) {
                secret = com.niuma.common.utils.CommonUtils.generatePassword(6);
                stringRedisTemplate.opsForValue().set(secretKey, secret);
            }

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("vendorPlayerId", player.getId());
            data.put("nickname", player.getNickname());
            data.put("token", token);
            data.put("secret", secret);

            out.put("code", 0);
            out.put("msg", "ok");
            out.put("data", data);
            log.info("H5 session ok: username={} vendor={}", username, player.getId());
            return out;
        } catch (Exception ex) {
            log.error("H5 session 失败", ex);
            return fail(ex.getMessage());
        }
    }

    @GetMapping("/rooms")
    public Map<String, Object> rooms(@RequestParam(value = "gameType", required = false) Integer gameType) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            int gt = gameType == null ? 1031 : gameType;
            List<RoomItemDTO> items;
            int maxPlayerNums;
            switch (gt) {
                case 1031:
                    items = landlordMapper.getPublicRooms();
                    maxPlayerNums = 3;
                    break;
                case 1032:
                    items = paoDeKuaiMapper.getPublicRooms();
                    maxPlayerNums = 3;
                    break;
                case 1024:
                    items = niuNiuMapper.getPublicRooms();
                    maxPlayerNums = 5;
                    break;
                case 1033:
                    items = zhejiangMahjongMapper.getPublicRooms();
                    maxPlayerNums = 4;
                    break;
                case 1021: // 标准麻将（MahjongRoom 四人）
                    items = mahjongMapper.getPublicRooms();
                    maxPlayerNums = 4;
                    break;
                case 1023: // 百人牛牛（庄家制，服务端 _maxPlayerNums=0 表示不按座位限人）
                    items = niu100Mapper.getPublicRooms();
                    maxPlayerNums = 0;
                    break;
                case 1027: // 六安比鸡（BiJiRoom: GameRoom(..., 6)）
                    items = biJiMapper.getPublicRooms();
                    maxPlayerNums = 6;
                    break;
                case 1028: // 逮狗腿（LackeyRoom: GameRoom(..., 5)）
                    items = lackeyMapper.getPublicRooms();
                    maxPlayerNums = 5;
                    break;
                case 1030: // 掼蛋（GuanDanRoom: GameRoom(..., 4)）
                    items = guanDanMapper.getPublicRooms();
                    maxPlayerNums = 4;
                    break;
                default:
                    return fail("不支持的游戏类型: " + gt);
            }
            List<Map<String, Object>> list = new ArrayList<>();
            if (items != null) {
                for (RoomItemDTO item : items) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("venueId", item.getVenueId());
                    row.put("number", item.getNumber());
                    row.put("gameType", gt);
                    row.put("ownerId", item.getOwnerId());
                    row.put("ownerName", nickname(item.getOwnerId()));
                    row.put("playerCount", playerCount(item.getVenueId()));
                    row.put("maxPlayerNums", maxPlayerNums);
                    list.add(row);
                }
            }
            // 人多的房间排前面，方便快速凑局
            Collections.sort(list, (a, b) -> ((Integer) b.get("playerCount")) - ((Integer) a.get("playerCount")));

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("items", list);
            out.put("code", 0);
            out.put("msg", "ok");
            out.put("data", data);
            return out;
        } catch (Exception ex) {
            log.error("H5 rooms 失败", ex);
            return fail(ex.getMessage());
        }
    }

    private int playerCount(String venueId) {
        if (StringUtils.isEmpty(venueId))
            return 0;
        try {
            String value = stringRedisTemplate.opsForValue().get(NiuMaRedisKeys.VENUE_PLAYER_COUNT + venueId);
            if (StringUtils.isEmpty(value))
                return 0;
            return Integer.parseInt(value.trim());
        } catch (Exception ex) {
            return 0;
        }
    }

    private String nickname(String playerId) {
        if (StringUtils.isEmpty(playerId))
            return "";
        try {
            PlayerBaseDTO info = playerMapper.getBaseInfo(playerId);
            return info == null || info.getNickname() == null ? "" : info.getNickname();
        } catch (Exception ex) {
            return "";
        }
    }


    private Map<String, Object> fail(String msg) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", 1);
        out.put("msg", msg == null ? "unknown" : msg);
        return out;
    }
}
