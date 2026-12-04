import io
s=io.open('slow_long_server.py',encoding='utf-8').read()
s=s.replace('else 8794','else 8795')
s=s.replace('"long.mp4"','"long_fast.mp4"')
io.open('slow_long_fast_server.py','w',encoding='utf-8').write(s)
print('ok')
