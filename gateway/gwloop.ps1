Set-Location "C:\Users\jeff\ascrcpy-p1-1216"
while($true){
  # 0.0.0.0 = 局域网 + Tailscale 都收；auto = 谁先发合法 PROBE/HELLO 就认谁当手机
  & "C:\nvm4w\nodejs\node.exe" "C:\Users\jeff\ascrcpy-p1-1216\gateway.js" 0.0.0.0 auto 41690 *>> "C:\Users\jeff\ascrcpy-p1-1216\gw-loop.log"
  Start-Sleep -Seconds 1
}
