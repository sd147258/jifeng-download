import io
s=io.open('slow_all_server.py',encoding='utf-8').read()
s=s.replace('SIZE = 8 * 1024 * 1024','SIZE = 41943040')
s=s.replace('"mix.bin"','"big.mp4"')
s=s.replace('PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8772','PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8773')
io.open('slow_all_mp4.py','w',encoding='utf-8').write(s)
print(s.count('big.mp4'), s.count('41943040'))
