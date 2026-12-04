import io
s=io.open('rebalance_server.py',encoding='utf-8').read()
s=s.replace('PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8770','PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8772')
s=s.replace('RATE_FAST = 320 * 1024','RATE_FAST = 20 * 1024')
s=s.replace('RATE_SLOW = 30 * 1024','RATE_SLOW = 20 * 1024')
s=s.replace('return RATE_SLOW if n == 8 else RATE_FAST','return RATE_FAST')
io.open('slow_all_server.py','w',encoding='utf-8').write(s)
print('ok')
