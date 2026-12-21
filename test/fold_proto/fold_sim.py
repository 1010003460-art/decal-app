import numpy as np, math
from PIL import Image

def H_sq(q):
    src=[(0,0),(1,0),(1,1),(0,1)]
    A=[];b=[]
    for (u,v),(x,y) in zip(src,q):
        A.append([u,v,1,0,0,0,-u*x,-v*x]);b.append(x)
        A.append([0,0,0,u,v,1,-u*y,-v*y]);b.append(y)
    h=np.linalg.solve(np.array(A,float),np.array(b,float))
    return np.append(h,1.).reshape(3,3)

def mp(M,x,y):
    p=M@np.array([x,y,1.]); return p[0]/p[2], p[1]/p[2]

q=[(630,270),(795,290),(805,395),(640,390)]
A=(710.6880036549727,279.78036407939067)
B=(746.0692265740153,393.2142189870914)
uTop=(A[0]-630)/165.0
uBot=(B[0]-640)/165.0
QL=[q[0],A,B,q[3]]
QR=[A,q[1],q[2],B]
HL=H_sq(QL); HR=H_sq(QR)
HLi=np.linalg.inv(HL); HRi=np.linalg.inv(HR)
pm=mp(HR,0,0.5); tl=mp(HLi,*pm)[1]
k=(2*tl-1)/(1-tl)
print("uTop,uBot,k",uTop,uBot,k)

W,H=980,658
img=np.array(Image.open('../building.png').convert('RGB'))
out=img.copy()
decal=np.array(Image.open('../../test/decal.png').convert('RGBA'),float)
dh,dw=decal.shape[:2]
cnt=0
inside_cnt=0
for y in range(H):
    for x in range(W):
        ip=(x+0.5,y+0.5)
        lx,ly=mp(HLi,*ip)
        if lx<=1.0:
            V=ly; uf=uTop+(uBot-uTop)*V; u,v=lx*uf,V
        else:
            rx,ry=mp(HRi,*ip)
            V=(1+k)*ry/(1+k*ry); uf=uTop+(uBot-uTop)*V; u,v=uf+rx*(1-uf),V
        if 0<=u<=1 and 0<=v<=1:
            inside_cnt+=1
            # decal local: assume center .5,.5 half .3, .3*340/1024 ~ .1
            nx=(u-0.5)/0.30; ny=(v-0.5)/(0.30*340/1024)
            if abs(nx)<=1 and abs(ny)<=1:
                tx=int((nx*0.5+0.5)*(dw-1)); ty=int((ny*0.5+0.5)*(dh-1))
                c=decal[ty,tx]
                if c[3]>5:
                    cnt+=1
                    a=c[3]/255.0
                    out[y,x]=(out[y,x]*(1-a)+c[:3]*a).astype(np.uint8)
print("inside uv",inside_cnt,"decal px",cnt)
Image.fromarray(out).save('../../test/android_probe/fold_cpu_sim.png')
