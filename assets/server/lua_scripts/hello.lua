--[[
    服务器欢迎脚本
    作者: KipicJoe
    说明: 玩家登录时在聊天框发一条欢迎消息（不是全屏欢迎界面，
          是聊天框里的绿色广播，3.3.5a 客户端不支持 Eluna 侧做全屏 UI）
--]]

local AUTHOR   = "KipicJoe"
local REALM    = "KipicJoe 的艾泽拉斯"
local MOTD     = "输入 |cffffff00.help|r 查看命令，|cffffff00.gm on|r 开启 GM 模式"

local function OnPlayerLogin(event, player)
    local name = player:GetName()
    player:SendBroadcastMessage("|cff00ff00[ " .. REALM .. " ]|r 欢迎回来，" .. name .. "！")
    player:SendBroadcastMessage("|cff00ff00[ 服务器 ]|r 作者：|cffffff00" .. AUTHOR .. "|r　　" .. MOTD)
end

RegisterPlayerEvent(3, OnPlayerLogin)   -- 3 = PLAY_EVENT_LOGIN
