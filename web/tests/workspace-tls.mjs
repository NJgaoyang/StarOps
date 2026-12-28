import {chromium} from 'playwright'
import assert from 'node:assert/strict'
const b=await chromium.launch({executablePath:process.env.CHROME_BIN,args:['--no-sandbox','--ignore-certificate-errors-spki-list='+process.env.PIN]})
const p=await b.newPage()
const origin='https://127.0.0.1:18187'
p.setDefaultTimeout(7000)
try{
 await p.goto(origin)
 await p.fill('[autocomplete=username]','admin')
 await p.fill('[autocomplete=current-password]','123456')
 await p.click('button.primary')
 await p.click('nav button[title=关于平台]')
 const cookies=await p.context().cookies()
 assert(cookies.length>=2&&cookies.every(c=>c.secure))
 await p.getByText('访问自检',{exact:true}).click()
 await p.getByText('SSE 分段送达').first().waitFor()
 console.log('PASS pinned HTTPS browser login, Secure cookies and SSE forwarded in two frames')
}finally{await b.close()}
